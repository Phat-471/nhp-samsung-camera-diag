package com.cameradiag.samsung.camera

import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CameraTestResult
import com.cameradiag.samsung.model.CheckStatus
import com.cameradiag.samsung.model.CheckType
import com.cameradiag.samsung.model.HardwareCheckItem
import com.cameradiag.samsung.model.TestStatus

enum class FaultCategory(val badgeVi: String) {
    HEALTHY("ỔN ĐỊNH"),
    SOFTWARE_CONFLICT("LỖI PHẦN MỀM / XUNG ĐỘT"),
    HARDWARE_MODULE("LỖI PHẦN CỨNG MẮT CAM / CÁP"),
    HARDWARE_MAIN_OR_POWER("LỖI PHẦN CỨNG MAIN / NGUỒN CHUNG"),
    OPTICS_OR_AF_HARDWARE("LỖI CƠ CẤU NÉT / QUANG HỌC"),
    INCONCLUSIVE("CHƯA ĐỦ DỮ LIỆU")
}

data class CrossSwitchStep(
    val cycle: Int,
    val label: String,
    val cameraId: String,
    val isFront: Boolean,
    val success: Boolean,
    val openMs: Long,
    val errorCode: String?,
    val errorTitle: String?
)

data class DiagnosticVerdict(
    val category: FaultCategory,
    val headline: String,
    val faultLocation: String,
    val explanation: String,
    val recommendedAction: String
)

object HardwareVsSoftwareDiagnoser {

    private fun isSoftwareConflictCode(code: String?): Boolean {
        if (code == null) return false
        return code.contains("IN_USE") ||
            code.contains("DISABLED") ||
            code.contains("SECURITY")
    }

    private fun isHardwareBusOrDeviceCode(code: String?): Boolean {
        if (code == null) return false
        return code.contains("CAMERA_DEVICE") ||
            code.contains("CAMERA_SERVICE") ||
            code.contains("DISCONNECTED") ||
            code.contains("CAMERA_ERROR") ||
            code.contains("TIMEOUT_OPEN") ||
            code.contains("TIMEOUT_NO_FRAMES") ||
            code.contains("STREAM_FROZEN") ||
            code.contains("SESSION_CONFIG_FAILED")
    }

    fun analyze(
        cameras: List<CameraDescriptor>,
        sweepResults: Map<String, CameraTestResult>,
        labChecks: Map<String, List<HardwareCheckItem>>,
        crossSteps: List<CrossSwitchStep>
    ): DiagnosticVerdict {
        if (sweepResults.isEmpty() && crossSteps.isEmpty() && labChecks.values.flatten().all { it.status == CheckStatus.PENDING }) {
            return DiagnosticVerdict(
                category = FaultCategory.INCONCLUSIVE,
                headline = "Chưa chạy kiểm tra chẩn đoán",
                faultLocation = "Chưa xác định",
                explanation = "Hãy bấm 'Quét toàn cụm' hoặc 'Test chéo Sau↔Trước' để app phân loại lỗi phần cứng hay phần mềm.",
                recommendedAction = "Chạy kiểm tra toàn cụm và test đảo chéo Sau ↔ Trước."
            )
        }

        val failedSweeps = sweepResults.values.filter { it.status == TestStatus.FAIL || it.status == TestStatus.WARNING }
        val failedCross = crossSteps.filter { !it.success }
        val allErrorCodes = (failedSweeps.mapNotNull { it.lastErrorCode } + failedCross.mapNotNull { it.errorCode })

        // 1. Pure software / background app conflict
        if (allErrorCodes.isNotEmpty() && allErrorCodes.all { isSoftwareConflictCode(it) }) {
            val impacted = failedSweeps.joinToString(", ") { "${it.displayLabel} (#${it.cameraId})" }
                .ifBlank { failedCross.map { it.label }.distinct().joinToString(", ") }
            return DiagnosticVerdict(
                category = FaultCategory.SOFTWARE_CONFLICT,
                headline = "Nghiêng về LỖI PHẦN MỀM / Xung đột app nền",
                faultLocation = impacted.ifBlank { "Dịch vụ Camera Android" },
                explanation = "Hệ thống trả về mã chiếm dụng (${allErrorCodes.distinct().joinToString()}). Không phải hỏng mắt camera; tiến trình khác (nhận diện khuôn mặt, Zalo, Messenger...) hoặc Camera HAL chưa nhả kết nối kịp.",
                recommendedAction = "Tắt mở khóa khuôn mặt (SmartFace), đóng toàn bộ app chạy nền hoặc khởi động lại máy vào Safe Mode để xác nhận."
            )
        }

        // 2. Cross-switch alternating Back <-> Front failure pattern
        val crossBackFails = failedCross.count { !it.isFront }
        val crossFrontFails = failedCross.count { it.isFront }
        val backWorksAtLeastOnce = crossSteps.any { !it.isFront && it.success }
        val frontWorksAtLeastOnce = crossSteps.any { it.isFront && it.success }

        if ((crossBackFails > 0 && crossFrontFails > 0) ||
            (failedCross.isNotEmpty() && (backWorksAtLeastOnce || frontWorksAtLeastOnce) &&
                failedCross.any { isHardwareBusOrDeviceCode(it.errorCode) })
        ) {
            val failSides = buildList {
                if (crossBackFails > 0) add("Camera Sau ($crossBackFails lỗi)")
                if (crossFrontFails > 0) add("Camera Trước ($crossFrontFails lỗi)")
            }.joinToString(" & ")
            return DiagnosticVerdict(
                category = FaultCategory.HARDWARE_MAIN_OR_POWER,
                headline = "LỖI PHẦN CỨNG: Xung đột nguồn / Socket khi đổi cam",
                faultLocation = "Mạch nguồn chung / Socket Sau ↔ Trước ($failSides)",
                explanation = "Khi chuyển đổi qua lại giữa Camera Sau và Camera Trước xuất hiện lỗi phần cứng (${failedCross.mapNotNull { it.errorCode }.distinct().joinToString()}). Hiện tượng 'mở được cam này thì cam kia lỗi' thường do IC nguồn camera (PMIC), đường I2C chung bị sụt áp/rò dòng từ 1 mắt cam, hoặc socket cáp tiếp xúc kém sau tháo lắp.",
                recommendedAction = "Cần kiểm tra kỹ thuật: (1) Thử tháo cách ly từng mắt cam (test chỉ gắn cam trước, rồi chỉ gắn cam sau), (2) Vệ sinh/ấn lại socket trên main, (3) Đo áp nguồn cấp camera tại chân socket trên main."
            )
        }

        // 3. Multiple independent camera modules failing with hardware codes
        val hwFailedCams = failedSweeps.filter { isHardwareBusOrDeviceCode(it.lastErrorCode) }
        val backFails = hwFailedCams.count {
            cameras.find { c -> c.uniqueKey == it.uniqueKey }?.facingLabel == "Sau"
        }
        val frontFails = hwFailedCams.count {
            cameras.find { c -> c.uniqueKey == it.uniqueKey }?.facingLabel == "Trước"
        }

        if (hwFailedCams.size >= 2 && backFails > 0 && frontFails > 0) {
            val names = hwFailedCams.joinToString(", ") { "${it.displayLabel} (${it.lastErrorCode})" }
            return DiagnosticVerdict(
                category = FaultCategory.HARDWARE_MAIN_OR_POWER,
                headline = "LỖI PHẦN CỨNG TRÊN MAIN / Nguồn cấp chung",
                faultLocation = "Cả cụm Sau & Trước: $names",
                explanation = "Nhiều cảm biến độc lập (cả trước và sau) đồng loạt báo lỗi phần cứng/HAL. Rất ít khi cả 2 cụm hỏng vật lý cùng lúc trừ khi nguồn cấp chung (Camera PMIC), đường I2C hoặc khối ISP trên main gặp sự cố.",
                recommendedAction = "Kiểm tra nguồn cấp camera trên mainboard và test cách ly từng cụm camera."
            )
        }

        // 4. Logical rear cluster (#0) + its physical sub-cameras failing while standalone lenses pass
        val logicalClusterFailed = hwFailedCams.any { it.physicalParentId == null && it.cameraId == "0" }
        val subCamsFailed = hwFailedCams.filter { it.physicalParentId == "0" }
        val sessionFailures = hwFailedCams.all { it.lastErrorCode == "SESSION_CONFIG_FAILED" }
        if (logicalClusterFailed && subCamsFailed.isNotEmpty() && sessionFailures) {
            val workingNames = sweepResults.values
                .filter { it.status == TestStatus.PASS }
                .joinToString(", ") { "${it.displayLabel} (#${it.cameraId})" }
            val workingSubCams = sweepResults.values.filter { it.physicalParentId == "0" && it.status == TestStatus.PASS }
            val failedNames = hwFailedCams.joinToString(", ") { "#${it.cameraId}" }
            val hasPriorPassOnSub = subCamsFailed.any { failed ->
                failed.successCount > 0 || labChecks[failed.uniqueKey]?.any { it.status == CheckStatus.PASS } == true
            }

            val (headline, explanation, action) = when {
                hasPriorPassOnSub -> Triple(
                    "LỖI CHẬP CHỜN CỤM CAMERA SAU (#0)",
                    "Các mắt cụm sau ($failedNames) từng hoạt động bình thường rồi đột ngột lỗi tạo luồng (SESSION_CONFIG_FAILED), trong khi ${workingNames.ifBlank { "các cam khác" }} vẫn chạy. Đây là dấu hiệu điển hình của lỏng socket FPC, đứt ngầm cáp hoặc sụt áp/chạm nhẹ 1 mắt trong cụm khi nóng/rung — KHÔNG phải lỗi do app.",
                    "Bước 1: Mở Camera gốc Samsung chuyển 1x/3x/5x xem có bị đen/văng không.\nBước 2: Tháo máy kiểm tra & vệ sinh/cách ly từng socket #5 (1x), #6 (3x), #7 (5x) để tìm đúng mắt gây rớt cụm #0.\nBước 3: Đo áp 2.8V AVDD / 1.2V DVDD tại chân socket cụm sau nếu tháo hết vẫn lỗi."
                )
                workingSubCams.isEmpty() -> Triple(
                    "LỖI PHẦN CỨNG / HAL CỤM CAMERA SAU (#0)",
                    "Cụm logical #0 và các ống kính bên trong ($failedNames) đều mở được ID nhưng HAL từ chối tạo luồng hình (SESSION_CONFIG_FAILED), trong khi các camera độc lập khác (${workingNames.ifBlank { "Không có" }}) vẫn bình thường. Nguyên nhân thường do 1 mắt trong cụm (đặc biệt cam chính #5 hoặc Tele #6/#7) bị chạm/lỗi cảm biến kéo sập cả cụm #0, hoặc đứt đường nguồn/I2C chung.",
                    "Bước 1: Kiểm tra Camera gốc Samsung ở 1x/3x/5x (nếu Camera gốc vẫn chụp bình thường thì chỉ là tương thích HAL; nếu Camera gốc cũng đen/lỗi thì chắc chắn hỏng phần cứng).\nBước 2: Tháo cách ly lần lượt từng mắt #5 (Chính) → #6 (3x) → #7 (5x) trên main để tìm mắt chạm.\nBước 3: Nếu tháo từng mắt vẫn không lên, kiểm tra IC nguồn PMIC & đường I2C cụm cam sau."
                )
                else -> Triple(
                    "LỖI RIÊNG MẮT CAMERA TRONG CỤM CAMERA SAU (${subCamsFailed.joinToString { "#${it.cameraId}" }})",
                    "Chỉ ${subCamsFailed.joinToString { it.displayLabel }} lỗi tạo luồng cùng #0, còn ${workingSubCams.joinToString { it.displayLabel }} vẫn hoạt động. Lỗi khu trú tại module hoặc socket của đúng mắt bị fail.",
                    "Bước 1: Vệ sinh & gắn lại socket riêng của ${subCamsFailed.joinToString { "#${it.cameraId}" }}.\nBước 2: Thay thử module mắt cam này nếu vệ sinh socket không hết."
                )
            }

            return DiagnosticVerdict(
                category = FaultCategory.HARDWARE_MODULE,
                headline = headline,
                faultLocation = "Cụm sau ($failedNames) lỗi tạo luồng; Các cam còn lại OK: ${workingNames.ifBlank { "Không có" }}",
                explanation = explanation,
                recommendedAction = action
            )
        }

        // 5. Single camera (or single cluster) hardware failure
        if (hwFailedCams.isNotEmpty()) {
            val camNames = hwFailedCams.joinToString("\n") {
                "• ${it.displayLabel} (ID #${it.cameraId}): ${it.lastErrorCode} (${it.successCount}/${it.totalAttempts} OK)"
            }
            val intermittent = hwFailedCams.any { it.successCount > 0 }
            val detailCause = if (intermittent) {
                "Mắt camera này lúc mở được lúc rớt — dấu hiệu điển hình của lỏng/oxy hóa socket cáp FPC, đứt ngầm cáp nối, hoặc cảm biến chập chờn."
            } else {
                "Mắt camera này không phản hồi / không tạo được luồng hình ảnh trong khi các mắt khác vẫn bình thường — nghi hỏng module mắt cam hoặc đứt cáp/mất áp tại socket riêng của mắt này."
            }
            return DiagnosticVerdict(
                category = FaultCategory.HARDWARE_MODULE,
                headline = if (intermittent) "LỖI PHẦN CỨNG CHẬP CHỜN (Cáp / Mắt cam)" else "LỖI PHẦN CỨNG MẮT CAMERA",
                faultLocation = camNames,
                explanation = detailCause,
                recommendedAction = "Vệ sinh/gắn lại socket của mắt cam bị lỗi; nếu vẫn lỗi thì thay thử module mắt cam đó để chốt giữa hỏng cam và đứt mạch socket trên main."
            )
        }

        // 6. Optics / AF / Black frame / Clarity hardware failures (ONLY when SENSOR_CONNECTION itself passed!)
        val opticsFailures = labChecks.values.flatMap { checks ->
            val connOk = checks.none {
                it.type == CheckType.SENSOR_CONNECTION && it.status == CheckStatus.FAIL
            }
            if (!connOk) emptyList()
            else checks.filter {
                (it.type == CheckType.AUTOFOCUS || it.type == CheckType.LENS_CLARITY_AWB || it.type == CheckType.DEAD_PIXEL) &&
                    (it.status == CheckStatus.FAIL || it.status == CheckStatus.WARNING)
            }
        }
        if (opticsFailures.isNotEmpty()) {
            val summary = opticsFailures.joinToString("; ") { "${it.title}: ${it.detail}" }
            return DiagnosticVerdict(
                category = FaultCategory.OPTICS_OR_AF_HARDWARE,
                headline = "LỖI PHẦN CỨNG QUANG HỌC / LẤY NÉT",
                faultLocation = summary,
                explanation = "Mắt camera vẫn kết nối và xuất khung hình nhưng bị lỗi lấy nét (kẹt motor VCM), tối đen hoặc sai màu/mờ.",
                recommendedAction = "Kiểm tra mặt kính ngoài; nếu kính sạch mà vẫn mờ/không lấy nét được thì lỗi nằm bên trong module mắt cam."
            )
        }

        // 7. All tested cameras & cross-switch passed
        return DiagnosticVerdict(
            category = FaultCategory.HEALTHY,
            headline = "CẢM BIẾN ĐẠT CHUẨN TẠI THỜI ĐIỂM TEST",
            faultLocation = "Các ống kính đã test đều mở & đổi Trước ↔ Sau bình thường",
            explanation = "Không ghi nhận lỗi phần cứng hay xung đột trong lượt test vừa chạy. Nếu máy vẫn lỗi lúc chụp ngoài thực tế, hãy chạy 'Test chập chờn 5x' hoặc test lúc máy nóng.",
            recommendedAction = "Chạy thêm 'Test chập chờn 5x' và 'Test chéo Sau ↔ Trước' nếu lỗi chỉ xuất hiện không thường xuyên."
        )
    }
}
