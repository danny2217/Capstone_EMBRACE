package com.example.embraceapp.data

import com.example.embraceapp.ble.BreathWave
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// ───────── 호흡 파형 서버 중계 ─────────
// 보호자 폰은 조끼와 블루투스로 연결되지 않으므로, 아동 폰이 받은 파형을 서버를 거쳐 넘겨준다.
//   아동 폰  : BreathWave 에 새로 쌓인 값을 0.5 초마다 POST /api/wave
//   보호자 폰: 0.5 초마다 GET /api/wave 로 새 값을 받아, 초당 25 개 속도로 BreathWave 에 넣는다
//             → 아동 폰과 같은 BreathWaveCanvas 로 부드럽게 그려진다 (약 2~3 초 늦게)
// 서버에 /api/wave 가 아직 없으면(업데이트 전) 실패만 하고, 화면은 예전처럼 호흡수 그래프를 보여 준다.
object WaveRelay {
    private const val UP_PERIOD_MS = 500L
    private const val DOWN_PERIOD_MS = 500L
    private const val RETRY_MS = 3_000L             // 실패하면 3 초 뒤 다시
    private const val MAX_UPLOAD = 250              // 한 번에 최대 10 초 분량 (밀린 옛 값은 버림)
    private const val FS = 25                       // BreathWave.FS 와 같음
    private const val TICK_MS = 1000L / 25          // 샘플 1 개 간격 (40 ms)
    private const val PREBUFFER = 25                // 약 1 초 모이면 재생 시작 (네트워크가 늦어도 끊기지 않게)
    private const val STALE_SEC = 5.0               // 이보다 오래 업로드가 없으면 옛 값은 안 그림

    // 서버가 파형 기능을 지원하는지: null = 아직 모름, true = 됨, false = 실패(서버 업데이트 전이거나 인터넷 문제)
    private val _serverOk = MutableStateFlow<Boolean?>(null)
    val serverOk: StateFlow<Boolean?> = _serverOk.asStateFlow()

    // ── 아동 폰 ──
    suspend fun upload(childId: String) = coroutineScope {
        _serverOk.value = null
        var sent = BreathWave.total()       // 지금부터 받는 값만 올림
        while (isActive) {
            val (tot, ys) = BreathWave.since(sent, MAX_UPLOAD)
            if (ys.isEmpty()) {
                sent = tot
                delay(UP_PERIOD_MS)
            } else if (ServerApi.postWave(childId, ys)) {
                sent = tot
                _serverOk.value = true
                delay(UP_PERIOD_MS)
            } else {
                _serverOk.value = false       // sent 는 그대로 → 다음에 최근 값부터 다시
                delay(RETRY_MS)
            }
        }
    }

    // ── 보호자 폰 ──
    suspend fun download(childId: String) = coroutineScope {
        _serverOk.value = null
        BreathWave.clear()
        val queue = ArrayDeque<Float>()
        val lock = Any()

        // 재생: 40 ms 마다 1 개씩 그래프에 넣음. 밀리면 조금 빨리, 너무 밀리면 한 번에 따라잡음
        launch {
            var playing = false
            while (isActive) {
                val out = synchronized(lock) {
                    val q = queue.size
                    if (q == 0) playing = false
                    else if (!playing && q >= PREBUFFER) playing = true
                    val take = when {
                        !playing -> 0
                        q > FS * 3 -> q - PREBUFFER        // 3 초 넘게 밀림 → 바로 따라잡기
                        q > FS * 3 / 2 -> 2                // 1.5 초 넘게 밀림 → 2 배속
                        else -> 1
                    }
                    FloatArray(take) { queue.removeFirst() }
                }
                if (out.isNotEmpty()) BreathWave.pushSamples(out)
                delay(TICK_MS)
            }
        }

        // 받기
        var after = 0L
        var first = true
        while (isActive) {
            val r = ServerApi.getWave(childId, after)
            if (r == null) {
                _serverOk.value = false
                delay(RETRY_MS)
                continue
            }
            _serverOk.value = true
            val fresh = r.ageSec != null && r.ageSec <= STALE_SEC
            if (fresh && r.ys.isNotEmpty()) {
                if (first) {
                    // 처음 받은 최근 30 초: 앞부분은 바로 그래프에 채우고, 끝 1 초만 재생 대기열로
                    val cut = maxOf(0, r.ys.size - PREBUFFER)
                    if (cut > 0) BreathWave.pushSamples(r.ys.copyOfRange(0, cut))
                    synchronized(lock) { for (i in cut until r.ys.size) queue.addLast(r.ys[i]) }
                } else {
                    synchronized(lock) { r.ys.forEach { queue.addLast(it) } }
                }
            }
            first = false
            after = r.lastIdx
            delay(DOWN_PERIOD_MS)
        }
    }
}
