package com.jp.elearningjp.mapper;

import com.jp.elearningjp.dto.request.curriculum.CourseCreateRequest;
import com.jp.elearningjp.dto.request.curriculum.CourseUpdateRequest;
import com.jp.elearningjp.dto.response.curriculum.CourseDetailResponse;
import com.jp.elearningjp.dto.response.curriculum.CourseResponse;
import com.jp.elearningjp.entity.curriculum.Course;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.MappingTarget;

@Mapper(componentModel = "spring")
public interface CourseMapper {

    Course toCourseEntity(CourseCreateRequest request);

    // teacherNames lấy từ course_teachers trong CourseService (gom theo trang)
    @Mapping(target = "teacherNames", ignore = true)
    CourseResponse toCourseResponse(Course course);

    // teacherNames lấy từ course_teachers trong CourseService
    @Mapping(target = "teacherNames", ignore = true)
    CourseDetailResponse toCourseDetailResponse(Course course);

    // version do VersionCheck kiểm tra, không bao giờ chép từ request vào entity (@Version)
    @Mapping(target = "version", ignore = true)
    void updateCourseFromRequest(CourseUpdateRequest request, @MappingTarget Course course);
}
