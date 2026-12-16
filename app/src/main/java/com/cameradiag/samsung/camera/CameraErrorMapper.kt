package com.cameradiag.samsung.camera

data class MappedCameraError(
    val code: String,
    val title: String,
    val detail: String,
    val probableCause: String
)

object CameraErrorMapper {

    // Mirrors CameraDevice.StateCallback error constants (1..5)
    const val ERROR_CAMERA_IN_USE = 1
    const val ERROR_MAX_CAMERAS_IN_USE = 2
    const val ERROR_CAMERA_DISABLED = 3
    const val ERROR_CAMERA_DEVICE = 4
    const val ERROR_CAMERA_SERVICE = 5

    // Mirrors CameraAccessException reason constants
    const val ACCESS_CAMERA_DISABLED = 1
    const val ACCESS_CAMERA_DISCONNECTED = 2
    const val ACCESS_CAMERA_ERROR = 3
    const val ACCESS_CAMERA_IN_USE = 4
    const val ACCESS_MAX_CAMERAS_IN_USE = 5

    fun fromDeviceError(error: Int): MappedCameraError {
        return when (error) {
            ERROR_CAMERA_IN_USE -> MappedCameraError(
                code = "ERR_CAMERA_IN_USE (1)",
                title = "Camera đang bị ứng dụng khác chiếm dụng",
                detail = "Hệ thống báo camera đang được mở bởi tiến trình khác.",
                probableCause = "Phần mềm: Có app chạy nền (Zalo, Messenger, FaceUnlock, đèn pin...) đang giữ camera. Thử khởi động lại máy."
            )
            ERROR_MAX_CAMERAS_IN_USE -> MappedCameraError(
                code = "ERR_MAX_CAMERAS_IN_USE (2)",
                title = "Vượt quá số lượng camera mở cùng lúc",
                detail = "Bộ xử lý ISP không thể mở thêm luồng camera mới.",
                probableCause = "Phần mềm / HAL: Camera trước đó chưa giải phóng hoàn toàn hoặc xung đột đa luồng."
            )
            ERROR_CAMERA_DISABLED -> MappedCameraError(
                code = "ERR_CAMERA_DISABLED (3)",
                title = "Camera bị vô hiệu hóa bởi hệ thống",
                detail = "Chính sách bảo mật / Device Policy đang chặn quyền mở camera.",
                probableCause = "Cài đặt / Bảo mật: Kiểm tra quyền truy cập Camera trong Cài đặt hoặc app quản lý thiết bị (MDM/Knox)."
            )
            ERROR_CAMERA_DEVICE -> MappedCameraError(
                code = "ERR_CAMERA_DEVICE (4)",
                title = "Lỗi phần cứng nghiêm trọng ở module camera",
                detail = "CameraDevice gặp lỗi nghiêm trọng (Fatal Error) và tự ngắt kết nối.",
                probableCause = "Phần cứng (rất cao): Lỏng/oxy hóa socket cáp FPC, đứt mạch cụm camera này, hoặc hỏng cảm biến/IC cấp nguồn."
            )
            ERROR_CAMERA_SERVICE -> MappedCameraError(
                code = "ERR_CAMERA_SERVICE (5)",
                title = "Dịch vụ Camera Service (HAL) bị treo/sập",
                detail = "Tiến trình cameraserver của Android không phản hồi hoặc vừa khởi động lại.",
                probableCause = "Phần cứng hoặc Firmware: Một module cam lỗi làm treo cả dịch vụ camera, hoặc lỗi driver/OneUI."
            )
            else -> MappedCameraError(
                code = "ERR_DEVICE_UNKNOWN ($error)",
                title = "Lỗi thiết bị camera không xác định",
                detail = "CameraDevice trả về mã lỗi $error.",
                probableCause = "Cần kiểm tra thêm logcat hệ thống để xác định nguyên nhân."
            )
        }
    }

    fun fromAccessException(reason: Int, message: String?): MappedCameraError {
        val rawMsg = message?.takeIf { it.isNotBlank() } ?: "Không có mô tả thêm"
        return when (reason) {
            ACCESS_CAMERA_DISABLED -> MappedCameraError(
                code = "ACCESS_DISABLED ($reason)",
                title = "Camera bị khóa bởi chính sách thiết bị",
                detail = rawMsg,
                probableCause = "Cài đặt hệ thống hoặc quyền riêng tư đang tắt cảm biến."
            )
            ACCESS_CAMERA_DISCONNECTED -> MappedCameraError(
                code = "ACCESS_DISCONNECTED ($reason)",
                title = "Mất kết nối tới module camera",
                detail = rawMsg,
                probableCause = "Phần cứng: Socket camera tiếp xúc chập chờn hoặc cảm biến vừa ngắt kết nối."
            )
            ACCESS_CAMERA_ERROR -> MappedCameraError(
                code = "ACCESS_CAMERA_ERROR ($reason)",
                title = "HAL từ chối mở camera (Lỗi phần cứng/driver)",
                detail = rawMsg,
                probableCause = "Phần cứng: Cảm biến không phản hồi lệnh I2C/MIPI hoặc bị lỗi nguồn."
            )
            ACCESS_CAMERA_IN_USE -> MappedCameraError(
                code = "ACCESS_IN_USE ($reason)",
                title = "Camera đang bận bởi app khác",
                detail = rawMsg,
                probableCause = "Đóng các app đang chạy nền và thử test lại."
            )
            ACCESS_MAX_CAMERAS_IN_USE -> MappedCameraError(
                code = "ACCESS_MAX_IN_USE ($reason)",
                title = "Đạt giới hạn băng thông ISP",
                detail = rawMsg,
                probableCause = "Quá nhiều luồng camera đang mở."
            )
            else -> MappedCameraError(
                code = "ACCESS_UNKNOWN ($reason)",
                title = "Lỗi CameraAccessException ($reason)",
                detail = rawMsg,
                probableCause = "Lỗi giao tiếp với dịch vụ Camera2."
            )
        }
    }

    fun timeoutOpen(timeoutMs: Long): MappedCameraError = MappedCameraError(
        code = "TIMEOUT_OPEN",
        title = "Quá thời gian chờ mở camera (${timeoutMs}ms)",
        detail = "Đã gọi openCamera() nhưng hệ thống không phản hồi onOpened hay onError.",
        probableCause = "Phần cứng / HAL treo: Cảm biến không phản hồi khởi tạo (thường gặp khi cáp chập chờn hoặc ISP bị kẹt)."
    )

    fun timeoutNoFrames(timeoutMs: Long): MappedCameraError = MappedCameraError(
        code = "TIMEOUT_NO_FRAMES",
        title = "Mở được camera nhưng KHÔNG có hình (${timeoutMs}ms)",
        detail = "Kết nối thành công nhưng 0 khung hình (frame) được gửi về (màn hình đen).",
        probableCause = "Phần cứng: Mất tín hiệu dữ liệu MIPI-CSI từ cảm biến về mainboard, hoặc treo màn trập/cảm biến."
    )

    fun sessionConfigFailed(detailMsg: String?): MappedCameraError = MappedCameraError(
        code = "SESSION_CONFIG_FAILED",
        title = "Không thể tạo luồng hiển thị (CaptureSession)",
        detail = detailMsg ?: "CameraCaptureSession.StateCallback.onConfigureFailed",
        probableCause = "Ống kính phụ này có thể không hỗ trợ cấu hình luồng trực tiếp hoặc HAL từ chối."
    )

    fun securityDenied(): MappedCameraError = MappedCameraError(
        code = "SECURITY_EXCEPTION",
        title = "Thiếu quyền truy cập Camera",
        detail = "Ứng dụng chưa được cấp quyền CAMERA.",
        probableCause = "Cấp quyền Camera cho ứng dụng và thử lại."
    )

    fun streamFrozen(stallMs: Long): MappedCameraError = MappedCameraError(
        code = "STREAM_FROZEN",
        title = "Camera bị đứng hình (${stallMs}ms không có frame mới)",
        detail = "Cảm biến đã mở nhưng ngừng gửi khung hình liên tục.",
        probableCause = "Phần cứng / Cáp FPC lỏng hoặc cảm biến bị quá nhiệt/treo giữa chừng."
    )
}
