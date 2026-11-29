package com.jp.elearningjp.controller.curriculum;

import com.jp.elearningjp.service.curriculum.CourseEditLockService;
import com.jp.elearningjp.shared.constants.ApiPaths;
import com.jp.elearningjp.shared.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.FieldDefaults;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Tag(name = "Course Edit Lock", description = "Khóa sửa khóa học theo phía (giáo viên / quản trị viên): mỗi phía 1 người sửa tại một thời điểm")
@RestController
@RequestMapping(ApiPaths.API_V1 + ApiPaths.Course.BASE)
@RequiredArgsConstructor
@FieldDefaults(level = AccessLevel.PRIVATE, makeFinal = true)
@SecurityRequirement(name = "bearerAuth")
public class CourseEditLockController {

    CourseEditLockService courseEditLockService;

    @Operation(summary = "[Admin/Teacher] Ai đang sửa khóa học (phía mình)",
            description = "Danh sách người đang trong phiên sửa của phía người gọi (giáo viên được giao / quản trị viên), "
                    + "chủ phiên đứng đầu; rỗng = chưa ai sửa")
    @PreAuthorize("hasAnyRole('ADMIN','TEACHER')")
    @GetMapping(ApiPaths.Course.EDIT_LOCK)
    public ApiResponse<List<CourseEditLockService.LockInfo>> current(@PathVariable Long courseId) {
        return ApiResponse.<List<CourseEditLockService.LockInfo>>builder()
                .success(true)
                .data(courseEditLockService.readForCurrentUser(courseId))
                .build();
    }

    @Operation(summary = "[Admin/Teacher] Bắt đầu sửa khóa học (lấy khóa)",
            description = "Người cùng phía đang sửa → sửa cùng. Chủ phiên (người vào sớm nhất) bấm Xong → cả phiên kết thúc, "
                    + "người còn lại ở lần ghi kế tiếp nhận 1258. Mỗi người sống 5 phút, gia hạn bằng PUT. Hai phía "
                    + "(giáo viên / quản trị viên) sửa hai bản nháp khác nhau nên không ảnh hưởng nhau")
    @PreAuthorize("hasAnyRole('ADMIN','TEACHER')")
    @PostMapping(ApiPaths.Course.EDIT_LOCK)
    public ApiResponse<CourseEditLockService.LockInfo> acquire(@PathVariable Long courseId) {
        return ApiResponse.<CourseEditLockService.LockInfo>builder()
                .success(true)
                .message("Đã bắt đầu sửa khóa học")
                .data(courseEditLockService.acquire(courseId))
                .build();
    }

    @Operation(summary = "[Admin/Teacher] Gia hạn khóa sửa khóa học",
            description = "Gọi định kỳ (60 giây) khi trang soạn đang mở. Hết hạn / chủ phiên đã Xong → 1258, bấm Sửa khóa học để bắt đầu lại")
    @PreAuthorize("hasAnyRole('ADMIN','TEACHER')")
    @PutMapping(ApiPaths.Course.EDIT_LOCK)
    public ApiResponse<Void> heartbeat(@PathVariable Long courseId) {
        courseEditLockService.heartbeat(courseId);
        return ApiResponse.<Void>builder().success(true).build();
    }

    @Operation(summary = "[Admin/Teacher] Xong — nhả khóa sửa khóa học",
            description = "Phần đã ghi vẫn nằm trong bản nháp của phía mình. Chủ phiên → kết thúc cả phiên (người cùng sửa bị đẩy ra); "
                    + "người khác → chỉ rời phiên. Không ở trong phiên thì bỏ qua")
    @PreAuthorize("hasAnyRole('ADMIN','TEACHER')")
    @DeleteMapping(ApiPaths.Course.EDIT_LOCK)
    public ApiResponse<Void> release(@PathVariable Long courseId) {
        courseEditLockService.release(courseId);
        return ApiResponse.<Void>builder().success(true).message("Đã kết thúc sửa khóa học").build();
    }
}
