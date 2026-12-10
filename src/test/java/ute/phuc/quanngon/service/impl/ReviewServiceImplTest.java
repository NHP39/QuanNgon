package ute.phuc.quanngon.service.impl;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;
import ute.phuc.quanngon.dto.CloudinaryUploadResult;
import ute.phuc.quanngon.dto.Request.CreateReviewRequest;
import ute.phuc.quanngon.dto.Request.UpdateReviewRequest;
import ute.phuc.quanngon.entity.*;
import ute.phuc.quanngon.enums.*;
import ute.phuc.quanngon.event.CacheInvalidationEvent;
import ute.phuc.quanngon.exception.*;
import ute.phuc.quanngon.repository.*;
import ute.phuc.quanngon.service.CloudinaryService;
import ute.phuc.quanngon.validator.ImageValidator;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ute.phuc.quanngon.config.RedisCacheConfig.FEATURED_EATERIES;

@ExtendWith(MockitoExtension.class)
class ReviewServiceImplTest {
    private static final String EMAIL = "user@example.com";
    @Mock private EateryRepository eateryRepository;
    @Mock private ReviewRepository reviewRepository;
    @Mock private ImageRepository imageRepository;
    @Mock private UserRepository userRepository;
    @Mock private CloudinaryService cloudinaryService;
    @Mock private ImageValidator imageValidator;
    @Mock private ApplicationEventPublisher eventPublisher;
    @InjectMocks private ReviewServiceImpl service;

    @Test
    void createReview_allowsOwnerAndMapsScoresAndUploadedImages() {
        // Kiểm tra người đăng quán vẫn đánh giá được và ảnh mới được liên kết đúng review.
        publicEatery();
        User owner = User.builder().id(2L).fullName("An").build();
        Eatery eatery = Eatery.builder().id(1L).owner(owner).build();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(owner));
        when(eateryRepository.getReferenceById(1L)).thenReturn(eatery);
        var file = file();
        when(cloudinaryService.upload(file)).thenReturn(new CloudinaryUploadResult("https://image/new", "new"));
        when(reviewRepository.saveAndFlush(any())).thenAnswer(call -> {
            Review review = call.getArgument(0);
            review.setReviewID(3L);
            review.getImages().getFirst().setId(4L);
            return review;
        });
        var result = service.createReview(1L, EMAIL, createRequest(), List.of(file));
        assertEquals(3L, result.id());
        assertEquals(4.25, result.averageRating());
        assertEquals("https://image/new", result.images().getFirst().imageUrl());
        ArgumentCaptor<Review> saved = ArgumentCaptor.forClass(Review.class);
        verify(reviewRepository).saveAndFlush(saved.capture());
        assertSame(owner, saved.getValue().getSender());
        assertSame(eatery, saved.getValue().getEatery());
        assertSame(saved.getValue(), saved.getValue().getImages().getFirst().getReview());
        assertNotNull(saved.getValue().getCreatedAt());
        verify(cloudinaryService).registerRollbackCleanup(List.of("new"));
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(FEATURED_EATERIES)));
    }

    @Test
    void createReview_acceptsNoImages() {
        // Kiểm tra đánh giá không kèm ảnh vẫn được lưu và tính điểm trung bình đúng.
        publicEatery();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(review().getSender()));
        when(reviewRepository.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        var result = service.createReview(1L, EMAIL, createRequest(), null);
        assertEquals(4.25, result.averageRating());
        assertTrue(result.images().isEmpty());
        verify(cloudinaryService, never()).upload(any());
    }

    @Test
    void createReview_rejectsDuplicateBeforeUpload() {
        // Kiểm tra người dùng chỉ đánh giá một lần và không upload khi đã có review.
        publicEatery();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(review().getSender()));
        when(reviewRepository.findCurrentUserReview(1L, EMAIL)).thenReturn(Optional.of(review()));
        assertThrows(ReviewConflictException.class, () -> service.createReview(1L, EMAIL, createRequest(), List.of(file())));
        verifyNoInteractions(cloudinaryService, imageValidator, eventPublisher);
        verify(reviewRepository, never()).saveAndFlush(any());
    }

    @Test
    void createReview_rejectsMissingUser() {
        // Kiểm tra người dùng không tồn tại không được gửi đánh giá.
        publicEatery();
        assertThrows(ResourceNotFoundException.class, () -> service.createReview(1L, EMAIL, createRequest(), null));
        verifyNoInteractions(cloudinaryService, eventPublisher);
    }

    @Test
    void createReview_validatesBeforeUploading() {
        // Kiểm tra ảnh không hợp lệ bị chặn trước mọi upload và lưu DB.
        publicEatery();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(review().getSender()));
        var files = List.of(file());
        doThrow(new InvalidImageException("invalid")).when(imageValidator).validateReviewImages(files);
        assertThrows(InvalidImageException.class, () -> service.createReview(1L, EMAIL, createRequest(), files));
        verifyNoInteractions(cloudinaryService, eventPublisher);
    }

    @Test
    void createReview_mapsOnlyReviewUniquenessViolation() {
        // Kiểm tra vi phạm khóa duy nhất của review được chuyển thành lỗi đã đánh giá.
        publicEatery();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(review().getSender()));
        var cause = new ConstraintViolationException("duplicate", new SQLException(), "uk_reviews_user_eatery");
        when(reviewRepository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("duplicate", cause));
        assertThrows(ReviewConflictException.class, () -> service.createReview(1L, EMAIL, createRequest(), null));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void createReview_preservesUnrelatedDatabaseFailure() {
        // Kiểm tra lỗi DB khác không bị đổi nhầm thành lỗi trùng đánh giá.
        publicEatery();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(review().getSender()));
        var failure = new DataIntegrityViolationException("other constraint");
        when(reviewRepository.saveAndFlush(any())).thenThrow(failure);
        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.createReview(1L, EMAIL, createRequest(), null)));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void createReview_uploadFailureRetainsAlreadyUploadedIdsForRollback() {
        // Kiểm tra lỗi upload giữa chừng vẫn giữ ID ảnh trước đó để callback rollback dọn dẹp.
        publicEatery();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(review().getSender()));
        MultipartFile first = file();
        MultipartFile second = file();
        when(cloudinaryService.upload(first)).thenReturn(new CloudinaryUploadResult("https://image/1", "first"));
        when(cloudinaryService.upload(second)).thenThrow(new IllegalStateException("upload failed"));
        assertThrows(IllegalStateException.class, () -> service.createReview(1L, EMAIL, createRequest(), List.of(first, second)));
        verify(cloudinaryService).registerRollbackCleanup(List.of("first"));
        verify(reviewRepository, never()).saveAndFlush(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void updateReview_replacesOnlyOwnImagesAndRegistersCleanup() {
        // Kiểm tra sửa review gỡ ảnh đúng quyền, thêm ảnh mới và đăng ký dọn ảnh đúng thời điểm.
        Review review = existingReview();
        Image removed = addImage(review, 4L);
        Image kept = addImage(review, 5L);
        var image = file();
        when(cloudinaryService.upload(image)).thenReturn(new CloudinaryUploadResult("https://image/new", "new"));
        when(reviewRepository.saveAndFlush(review)).thenReturn(review);
        var before = review.getCreatedAt();
        var result = service.updateCurrentUserReview(1L, EMAIL, updateRequest(List.of(4L, 4L)), List.of(image));
        assertNull(removed.getReview());
        assertTrue(review.getImages().contains(kept));
        assertEquals(2, result.images().size());
        assertEquals("Nội dung đã cập nhật", result.content());
        assertTrue(review.getCreatedAt().isAfter(before));
        verify(cloudinaryService).registerCommitCleanup(List.of("image-4"));
        verify(cloudinaryService).registerRollbackCleanup(List.of("new"));
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(FEATURED_EATERIES)));
    }

    @Test
    void updateReview_rejectsForeignImageWithoutChangingReview() {
        // Kiểm tra không xóa ảnh thuộc review khác và không thay đổi nội dung hiện có.
        Review review = existingReview();
        addImage(review, 4L);
        assertThrows(InvalidImageException.class,
                () -> service.updateCurrentUserReview(1L, EMAIL, updateRequest(List.of(99L)), null));
        assertEquals(1, review.getImages().size());
        assertEquals("Đánh giá ban đầu", review.getContent());
        verifyNoInteractions(cloudinaryService, eventPublisher);
    }

    @Test
    void updateReview_enforcesTotalImageLimitAfterRemoval() {
        // Kiểm tra tổng ảnh giữ lại cộng ảnh mới không vượt bốn ảnh.
        Review review = existingReview();
        for (long id = 1; id <= 4; id++) addImage(review, id);
        assertThrows(InvalidImageException.class,
                () -> service.updateCurrentUserReview(1L, EMAIL, updateRequest(List.of()), List.of(file())));
        assertEquals(4, review.getImages().size());
        verifyNoInteractions(cloudinaryService, eventPublisher);
    }

    @Test
    void deleteReview_onlyDeletesCurrentUsersReviewAndDefersImageCleanup() {
        // Kiểm tra xóa review hiện tại và chỉ yêu cầu dọn ảnh sau commit.
        Review review = existingReview();
        addImage(review, 4L);
        service.deleteCurrentUserReview(1L, EMAIL);
        verify(reviewRepository).delete(review);
        verify(cloudinaryService).registerCommitCleanup(List.of("image-4"));
        verify(cloudinaryService, never()).deleteUploadedImages(anyList());
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(FEATURED_EATERIES)));
    }

    @Test
    void missingReview_isEmptyForReadButNotFoundForMutations() {
        // Kiểm tra chưa đánh giá trả rỗng khi đọc và trả lỗi khi sửa hoặc xóa.
        publicEatery();
        assertTrue(service.getCurrentUserReview(1L, EMAIL).isEmpty());
        assertThrows(ResourceNotFoundException.class, () -> service.updateCurrentUserReview(1L, EMAIL, updateRequest(List.of()), null));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteCurrentUserReview(1L, EMAIL));
        verifyNoInteractions(imageRepository, cloudinaryService, eventPublisher);
    }

    @Test
    void getCurrentUserReview_mapsAuthorAndBatchLoadedImages() {
        // Kiểm tra API review cá nhân ghép đúng tác giả, điểm và ảnh.
        existingReview();
        ReviewImageProjection image = mock(ReviewImageProjection.class);
        when(image.getId()).thenReturn(8L);
        when(image.getImageUrl()).thenReturn("https://image/8");
        when(imageRepository.findReviewImages(List.of(3L))).thenReturn(List.of(image));
        var result = service.getCurrentUserReview(1L, EMAIL).orElseThrow();
        assertEquals(4.25, result.averageRating());
        assertEquals(2L, result.author().userId());
        assertEquals(8L, result.images().getFirst().id());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {EMAIL})
    void getPublicReviews_passesViewerToRepositoryAndGroupsImages(String viewer) {
        // Kiểm tra danh tính người xem được truyền xuống repo để loại review ghim và ảnh được gom đúng review.
        publicEatery();
        Review first = review();
        Review second = review();
        second.setReviewID(9L);
        var pageable = PageRequest.of(1, 2);
        when(reviewRepository.findReviews(1L, viewer, "newest", pageable))
                .thenReturn(new PageImpl<>(List.of(first, second), pageable, 6));
        ReviewImageProjection image = mock(ReviewImageProjection.class);
        when(image.getReviewId()).thenReturn(9L);
        when(image.getId()).thenReturn(12L);
        when(imageRepository.findReviewImages(List.of(3L, 9L))).thenReturn(List.of(image));
        var result = service.getPublicEateryReviews(1L, viewer, "newest", 1, 2);
        assertEquals(6, result.totalElements());
        assertEquals(3, result.totalPages());
        assertTrue(result.content().getFirst().images().isEmpty());
        assertEquals(12L, result.content().getLast().images().getFirst().id());
        verify(imageRepository, times(1)).findReviewImages(anyList());
    }

    @Test
    void emptyReviewPage_skipsImageQuery() {
        // Kiểm tra không truy vấn ảnh khi trang đánh giá không có dữ liệu.
        publicEatery();
        when(reviewRepository.findReviews(1L, null, "newest", PageRequest.of(0, 6)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 6), 0));
        assertTrue(service.getPublicEateryReviews(1L, null, "newest", 0, 6).content().isEmpty());
        verifyNoInteractions(imageRepository);
    }

    @Test
    void unavailableEatery_blocksEveryReviewOperation() {
        // Kiểm tra quán không công khai chặn cả đọc, tạo, sửa và xóa đánh giá.
        assertThrows(ResourceNotFoundException.class, () -> service.createReview(1L, EMAIL, createRequest(), null));
        assertThrows(ResourceNotFoundException.class, () -> service.getCurrentUserReview(1L, EMAIL));
        assertThrows(ResourceNotFoundException.class, () -> service.getPublicEateryReviews(1L, null, "newest", 0, 6));
        assertThrows(ResourceNotFoundException.class, () -> service.updateCurrentUserReview(1L, EMAIL, updateRequest(List.of()), null));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteCurrentUserReview(1L, EMAIL));
        verifyNoInteractions(reviewRepository, userRepository, cloudinaryService, eventPublisher);
    }

    private void publicEatery() {
        when(eateryRepository.existsByIdAndStatus(1L, EateryStatus.APPROVED)).thenReturn(true);
    }

    private Review existingReview() {
        publicEatery();
        Review review = review();
        when(reviewRepository.findCurrentUserReview(1L, EMAIL)).thenReturn(Optional.of(review));
        return review;
    }

    private Review review() {
        return Review.builder().reviewID(3L).sender(User.builder().id(2L).fullName("An").build())
                .foodQuantity(5).serviceQuantity(4).space(3).cleanliness(5)
                .content("Đánh giá ban đầu").createdAt(LocalDateTime.of(2026, 1, 1, 0, 0)).build();
    }

    private Image addImage(Review review, long id) {
        Image image = Image.builder().id(id).publicId("image-" + id).url("https://image/" + id).review(review).build();
        review.getImages().add(image);
        return image;
    }

    private CreateReviewRequest createRequest() {
        return new CreateReviewRequest(5, 4, 3, 5, "Nội dung đánh giá");
    }

    private UpdateReviewRequest updateRequest(List<Long> removed) {
        return new UpdateReviewRequest(4, 4, 4, 4, "Nội dung đã cập nhật", removed);
    }

    private MultipartFile file() {
        return new MockMultipartFile("images", "review.png", "image/png", new byte[]{1});
    }
}
