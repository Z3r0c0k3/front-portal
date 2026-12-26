package dev.frontconsole.launcher

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun DoorWatchModelPanel(
    watch: DoorWatch, enabled: Boolean, pick: () -> Unit, readFile: () -> Unit,
    install: () -> Unit, run: (suspend () -> Unit) -> Unit
) {
    val models = watch.models
    val pack = models.pending ?: models.installed
    var details by remember(pack) { mutableStateOf(false) }
    var confirm by remember(pack) { mutableStateOf(false) }
    var checked by remember(pack) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("얼굴 인식 모델", fontWeight = FontWeight.Bold, fontSize = 17.sp)
        Text("사용 중 · ${models.title}", color = Tokens.accent)
        Text("기존 SFace 등록은 유지됩니다. 관리 잠금은 계속 SFace나 비밀번호로 해제합니다.",
            color = Tokens.subdued, fontSize = 14.sp, lineHeight = 20.sp)
        if (models.corrupt) {
            Text("추가 모델을 읽지 못해 기본 모델로 복귀했습니다.", color = Tokens.danger)
        } else if (pack == null) {
            Text("직접 준비한 .dwmodel 파일만 사용하세요. 파일을 선택하고 돌아오면 관리 잠금을 다시 풀어 주세요.",
                fontSize = 14.sp, lineHeight = 20.sp)
            OutlinedButton(pick, Modifier.fillMaxWidth(), enabled = enabled) { Text("모델 파일 선택") }
            TextButton(readFile, enabled = enabled) { Text("앱 폴더의 DoorWatch.dwmodel 읽기") }
        } else {
            Text(pack.title, fontWeight = FontWeight.SemiBold)
            Text("검출 신뢰도 ${pack.confidence} · 얼굴 유사도 ${pack.space.threshold}", fontSize = 14.sp)
            TextButton({ details = !details }) { Text(if (details) "고지 접기" else "출처와 라이선스 보기") }
            if (details) Text(pack.notice, fontSize = 13.sp, lineHeight = 19.sp)
            if (models.pending != null) {
                Text("파일 SHA-256\n${pack.checksum}", fontSize = 13.sp, lineHeight = 19.sp)
                Text("EdgeFace는 비영리용입니다. InsightFace의 공개 SCRFD 가중치는 비영리 연구용이며 상시 운영에는 별도 권한을 확인하세요.",
                    color = Tokens.subdued, fontSize = 14.sp, lineHeight = 20.sp)
                Row {
                    Checkbox(checked, { checked = it }, enabled = enabled)
                    Text("직접 만든 파일의 지문과 사용 조건을 확인했습니다.", Modifier.weight(1f),
                        fontSize = 14.sp, lineHeight = 20.sp)
                }
                Button(install, Modifier.fillMaxWidth(), enabled = enabled && checked) { Text("실행 검사 후 설치") }
                TextButton({ run { models.discard() } }, enabled = enabled) { Text("가져오기 취소") }
            } else if (!models.registered) {
                Text("기본 등록과 대조하면서 정면과 양쪽 얼굴을 새로 등록합니다.", fontSize = 14.sp)
                Button({ watch.beginEnrollment(edge = true) }, Modifier.fillMaxWidth(),
                    enabled = enabled && watch.permitted) { Text("EdgeFace 얼굴 등록") }
            } else {
                Button({ run { watch.useEdge(!models.enabled) } }, Modifier.fillMaxWidth(),
                    enabled = enabled && !confirm) {
                    Text(if (models.enabled) "YuNet + SFace로 복귀" else "추가 모델 사용")
                }
                Text("주간·야간 추가 등록은 현재 선택한 모델에만 저장됩니다.", fontSize = 14.sp)
            }
        }
        if (models.installed != null || models.corrupt) {
            if (confirm) Text("추가 모델과 EdgeFace 전용 등록을 지울까요? SFace 등록은 유지합니다.",
                color = Tokens.danger, fontSize = 14.sp)
            TextButton({
                if (!confirm) confirm = true
                else run {
                    watch.useEdge(false)
                    models.remove()
                }
            }, enabled = enabled) { Text(if (confirm) "삭제 확인" else "추가 모델 삭제", color = Tokens.danger) }
            if (confirm) TextButton({ confirm = false }, enabled = enabled) { Text("취소") }
        }
    }
}
