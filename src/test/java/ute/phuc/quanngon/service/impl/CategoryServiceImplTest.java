package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import ute.phuc.quanngon.dto.Request.CategoryNameRequest;
import ute.phuc.quanngon.dto.Response.AdminCategoryResponse;
import ute.phuc.quanngon.entity.Category;
import ute.phuc.quanngon.event.CacheInvalidationEvent;
import ute.phuc.quanngon.exception.*;
import ute.phuc.quanngon.repository.CategoryRepository;
import ute.phuc.quanngon.repository.EateryRepository;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ute.phuc.quanngon.config.RedisCacheConfig.*;

@ExtendWith(MockitoExtension.class)
class CategoryServiceImplTest {
    @Mock private CategoryRepository categoryRepository;
    @Mock private EateryRepository eateryRepository;
    @Mock private ApplicationEventPublisher eventPublisher;
    @InjectMocks private CategoryServiceImpl service;

    @Test
    void getAllCategories_mapsIdAndName() {
        // Kiểm tra danh sách danh mục chỉ trả ID và tên.
        when(categoryRepository.findAll()).thenReturn(List.of(Category.builder().id(1L).name("Món Việt").build()));
        var result = service.getAllCategories();
        assertEquals(1, result.size());
        assertEquals("Món Việt", result.getFirst().name());
        assertEquals(1L, result.getFirst().id());
    }

    @Test
    void getAdminCategories_preservesPaginationAndTrimsKeyword() {
        // Kiểm tra chuẩn hóa từ khóa và giữ metadata phân trang.
        var pageable = PageRequest.of(1, 6, Sort.by("id").descending());
        var row = new AdminCategoryResponse(1L, "Món Việt", 3L);
        when(categoryRepository.searchAdminCategories("Việt", pageable))
                .thenReturn(new PageImpl<>(List.of(row), pageable, 7));
        var result = service.getAdminCategories("  Việt  ", 1, 6);
        assertEquals(List.of(row), result.content());
        assertEquals(7, result.totalElements());
        assertEquals(2, result.totalPages());
        assertEquals(1, result.page());
    }

    @Test
    void createCategory_normalizesUnicodeWhitespaceAndInvalidatesCache() {
        // Kiểm tra gộp khoảng trắng Unicode trước khi kiểm tra trùng và lưu.
        when(categoryRepository.save(any(Category.class))).thenAnswer(call -> {
            Category category = call.getArgument(0);
            category.setId(2L);
            return category;
        });
        var result = service.createCategory(new CategoryNameRequest("  Món\u00a0 \tViệt  "));
        assertEquals("Món Việt", result.name());
        assertEquals(0L, result.eateryCount());
        verify(categoryRepository).existsByNormalizedNameExcludingId("Món Việt", null);
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(CATEGORIES)));
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 80})
    void createCategory_acceptsBoundaryLengths(int length) {
        // Kiểm tra tên có độ dài đúng biên được chấp nhận.
        when(categoryRepository.save(any(Category.class))).thenAnswer(call -> call.getArgument(0));
        assertEquals(length, service.createCategory(new CategoryNameRequest("a".repeat(length))).name().length());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "a"})
    void createCategory_rejectsMissingOrShortName(String name) {
        // Kiểm tra tên rỗng hoặc ngắn không được lưu hay phát sự kiện cache.
        assertThrows(InvalidCategoryException.class, () -> service.createCategory(new CategoryNameRequest(name)));
        verifyNoInteractions(categoryRepository, eventPublisher);
    }

    @Test
    void createCategory_rejectsTooLongName() {
        // Kiểm tra tên vượt 80 ký tự bị từ chối.
        assertThrows(InvalidCategoryException.class,
                () -> service.createCategory(new CategoryNameRequest("a".repeat(81))));
        verifyNoInteractions(categoryRepository, eventPublisher);
    }

    @Test
    void createCategory_rejectsDuplicateName() {
        // Kiểm tra không lưu tên đã tồn tại sau chuẩn hóa.
        when(categoryRepository.existsByNormalizedNameExcludingId("Món Việt", null)).thenReturn(true);
        assertThrows(CategoryConflictException.class,
                () -> service.createCategory(new CategoryNameRequest("Món Việt")));
        verify(categoryRepository, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void updateCategory_excludesOwnIdAndInvalidatesBothCaches() {
        // Kiểm tra sửa tên loại trừ chính danh mục và làm mới cả cache quán nổi bật.
        Category category = Category.builder().id(1L).name("Cũ").build();
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(category));
        when(categoryRepository.save(category)).thenReturn(category);
        when(eateryRepository.countByCategory_Id(1L)).thenReturn(4L);
        var result = service.updateCategory(1L, new CategoryNameRequest("  Mới "));
        assertEquals("Mới", result.name());
        assertEquals(4L, result.eateryCount());
        verify(categoryRepository).existsByNormalizedNameExcludingId("Mới", 1L);
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(CATEGORIES, FEATURED_EATERIES)));
    }

    @Test
    void updateCategory_rejectsDuplicateWithoutMutatingName() {
        // Kiểm tra tên trùng với danh mục khác không làm thay đổi dữ liệu.
        Category category = Category.builder().id(1L).name("Cũ").build();
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(category));
        when(categoryRepository.existsByNormalizedNameExcludingId("Mới", 1L)).thenReturn(true);
        assertThrows(CategoryConflictException.class, () -> service.updateCategory(1L, new CategoryNameRequest("Mới")));
        assertEquals("Cũ", category.getName());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void deleteCategory_rejectsCategoryUsedByAnyEatery() {
        // Kiểm tra không xóa danh mục đang được quán sử dụng.
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(new Category()));
        when(eateryRepository.existsByCategory_Id(1L)).thenReturn(true);
        assertThrows(CategoryConflictException.class, () -> service.deleteCategory(1L));
        verify(categoryRepository, never()).delete(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void deleteCategory_deletesUnusedCategoryAndInvalidatesCache() {
        // Kiểm tra xóa danh mục chưa được sử dụng và phát sự kiện cache.
        Category category = new Category();
        when(categoryRepository.findById(1L)).thenReturn(Optional.of(category));
        service.deleteCategory(1L);
        verify(categoryRepository).delete(category);
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(CATEGORIES)));
    }

    @Test
    void updateAndDelete_rejectMissingCategory() {
        // Kiểm tra sửa hoặc xóa ID không tồn tại trả đúng lỗi.
        assertThrows(ResourceNotFoundException.class, () -> service.updateCategory(1L, new CategoryNameRequest("Mới")));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteCategory(1L));
        verifyNoInteractions(eventPublisher);
    }
}
