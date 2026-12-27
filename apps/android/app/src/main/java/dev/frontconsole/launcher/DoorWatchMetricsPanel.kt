package dev.frontconsole.launcher

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

private fun thermalLabel(context: Context): String {
    if (Build.VERSION.SDK_INT < 29) return "확인 불가"
    return try {
        when (context.getSystemService(PowerManager::class.java)?.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "정상"
            PowerManager.THERMAL_STATUS_LIGHT -> "약간 높음"
            PowerManager.THERMAL_STATUS_MODERATE -> "중간"
            PowerManager.THERMAL_STATUS_SEVERE -> "높음"
            PowerManager.THERMAL_STATUS_CRITICAL -> "매우 높음"
            PowerManager.THERMAL_STATUS_EMERGENCY, PowerManager.THERMAL_STATUS_SHUTDOWN -> "위험"
            else -> "확인 불가"
        }
    } catch (_: Exception) {
        "확인 불가"
    }
}

private fun rate(errors: Int, count: Int) = if (count == 0) "판정 없음" else
    String.format(Locale.KOREA, "%d/%d · %.1f%%", errors, count, 100.0 * errors / count)

@Composable
internal fun DoorWatchMetricsPanel(metrics: DoorWatchMetrics, monitoring: Boolean, model: String? = null) {
    val context = LocalContext.current
    val trial by metrics.trial.collectAsState()
    val current = trial?.takeIf { monitoring }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)
        .background(Tokens.cardAlt, RoundedCornerShape(16.dp)).padding(15.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("조명별 얼굴 인식 비교", fontWeight = FontWeight.Bold, fontSize = 16.sp)
        if (model != null) Text("기본 YuNet + SFace와 $model 비교 · 측정을 마치면 이전 모델로 돌아갑니다.",
            color = Tokens.subdued, fontSize = 14.sp, lineHeight = 20.sp)
        if (current != null) {
            TrialResults(current, context, model)
            if (current.running) {
                OutlinedButton(metrics::finish, Modifier.fillMaxWidth()) { Text("측정 마치고 자동 전환 재개") }
            } else {
                TextButton(metrics::stop) { Text("결과 지우기") }
            }
        }
        if (current?.running != true) {
            Text(when {
                !monitoring -> "얼굴 등록과 카메라 권한을 확인하고 얼굴 자동 모드를 켜 주세요."
                current != null -> "새 측정을 시작하면 이전 결과가 지워져요."
                else -> "최대 ${DoorWatchMetrics.MAX_FRAMES}프레임 또는 ${DoorWatchMetrics.DURATION_MS / 1000}초 동안 자동 경계 전환을 보류해요."
            }, color = Tokens.subdued, fontSize = 14.sp, lineHeight = 21.sp)
            if (monitoring) Text("한 분만 카메라 앞에 서 주세요. 타인은 미리 동의한 경우에만 측정하며, 얼굴을 대조할 수 있는 화면만 셉니다.",
                fontSize = 14.sp, lineHeight = 21.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ metrics.start(true, SystemClock.elapsedRealtime()) }, Modifier.weight(1f),
                    enabled = monitoring, contentPadding = PaddingValues(6.dp)) { Text("본인 측정") }
                OutlinedButton({ metrics.start(false, SystemClock.elapsedRealtime()) }, Modifier.weight(1f),
                    enabled = monitoring, contentPadding = PaddingValues(6.dp)) { Text("동의한 타인 측정") }
            }
        }
        Text("이 기기에서만 보는 프레임 단위 진단이에요. 생체 인증 성능을 보증하지 않아요. 화면을 벗어나면 결과가 지워져요.",
            color = Tokens.subdued, fontSize = 13.sp, lineHeight = 19.sp)
    }
}

@Composable
private fun TrialResults(trial: DoorWatchMetrics.Trial, context: Context, model: String?) {
    var seconds by remember(trial.startedAt) { mutableLongStateOf(DoorWatchMetrics.DURATION_MS / 1000) }
    var thermal by remember(trial.startedAt) { mutableStateOf("확인 중") }
    LaunchedEffect(trial.startedAt, trial.running) {
        while (true) {
            thermal = thermalLabel(context)
            if (!trial.running) break
            val left = trial.startedAt + DoorWatchMetrics.DURATION_MS - SystemClock.elapsedRealtime()
            if (left <= 0) break
            seconds = (left + 999) / 1000
            delay(minOf(1_000L, left))
        }
    }
    val kind = if (trial.owner) "본인 거부율" else "타인 수락률"
    val phase = if (trial.running) "측정 중 · ${seconds}초 이내 종료" else "측정 완료"
    Text("$kind · $phase", color = Tokens.accent, fontWeight = FontWeight.SemiBold)
    if (trial.running) Text("현재 경계 상태를 유지하고 있어요.", fontSize = 14.sp)
    Text("YuNet + SFace 기본   ${rate(trial.baselineErrors, trial.compared)}", fontSize = 15.sp)
    Text("${model ?: "조명별 등록"}·연속 확인   ${rate(trial.enhancedErrors, trial.compared)}", fontSize = 15.sp)
    Text("전체 ${trial.frames}프레임 · 같은 화면 비교 ${trial.compared} · 제외 ${trial.frames - trial.compared}",
        color = Tokens.subdued, fontSize = 13.sp, lineHeight = 19.sp)
    val timing = trial.meanMs?.let { "평균 ${it}ms · 최대 ${trial.peakMs}ms" } ?: "측정값 없음"
    if (trial.timedPairs > 0) Text("평균 처리 시간 · 새 모델 ${trial.activeMs / trial.timedPairs}ms · 기본 모델 및 결과 전달 ${trial.referenceMs / trial.timedPairs}ms",
        fontSize = 14.sp, lineHeight = 21.sp)
    Text("전체 처리 시간  $timing\n기기 발열  $thermal",
        fontSize = 14.sp, lineHeight = 21.sp)
}
