package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.*;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.multipart.MultipartFile;
import ute.phuc.quanngon.dto.CloudinaryUploadResult;
import ute.phuc.quanngon.dto.Request.*;
import ute.phuc.quanngon.dto.Response.*;
import ute.phuc.quanngon.entity.*;
import ute.phuc.quanngon.enums.*;
import ute.phuc.quanngon.event.CacheInvalidationEvent;
import ute.phuc.quanngon.exception.*;
import ute.phuc.quanngon.repository.*;
import ute.phuc.quanngon.service.CloudinaryService;
import ute.phuc.quanngon.service.FeaturedEateryService;
import ute.phuc.quanngon.validator.ImageValidator;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ute.phuc.quanngon.config.RedisCacheConfig.*;

@ExtendWith(MockitoExtension.class)
class EateryOperationsTest {
    private static final String EMAIL = "owner@example.com";
    @Mock private EateryRepository eateryRepository;
    @Mock private ImageRepository imageRepository;
    @Mock private ReviewRepository reviewRepository;
    @Mock private UserRepository userRepository;
    @Mock private CategoryRepository categoryRepository;
    @Mock private ImageValidator imageValidator;
    @Mock private CloudinaryService cloudinaryService;
    @Mock private FavoriteRepository favoriteRepository;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private FeaturedEateryService featuredEateryService;
    @InjectMocks private EateryServiceImpl service;

    @Test
    void publicDetail_mapsAddressCriteriaAndThumbnailFirst() {
        // Kiểm tra chi tiết công khai tính điểm đúng và sắp ảnh đại diện trước ảnh phụ theo ID.
        Eatery eatery = eatery(EateryStatus.APPROVED);
        addImage(eatery, 8, ImageType.GALLERY);
        addImage(eatery, 7, ImageType.THUMBNAIL);
        addImage(eatery, 6, ImageType.GALLERY);
        when(eateryRepository.findPublicEateryDetail(1L)).thenReturn(Optional.of(eatery));
        EateryReviewSummary summary = mock(EateryReviewSummary.class);
        when(summary.getFoodQuantity()).thenReturn(4.5);
        when(summary.getServiceQuantity()).thenReturn(4.0);
        when(summary.getSpace()).thenReturn(3.5);
        when(summary.getCleanliness()).thenReturn(5.0);
        when(summary.getReviewCount()).thenReturn(2L);
        when(reviewRepository.summarizeByEateryId(1L)).thenReturn(summary);
        var result = service.getPublicEateryDetail(1L);
        assertEquals(4.25, result.averageRating());
        assertEquals(2, result.reviewCount());
        assertEquals(3.5, result.criteriaAverages().space());
        assertEquals("TP.HCM", result.address().province());
        assertEquals(List.of(7L, 6L, 8L), result.images().stream().map(ImageResponse::id).toList());
    }

    @Test
    void publicDetail_handlesNoReviews() {
        // Kiểm tra quán chưa được đánh giá trả số lượng và điểm bằng 0.
        when(eateryRepository.findPublicEateryDetail(1L)).thenReturn(Optional.of(eatery(EateryStatus.APPROVED)));
        when(reviewRepository.summarizeByEateryId(1L)).thenReturn(mock(EateryReviewSummary.class));
        var result = service.getPublicEateryDetail(1L);
        assertEquals(0, result.averageRating());
        assertEquals(0, result.reviewCount());
        assertTrue(result.images().isEmpty());
    }

    @Test
    void publicDetail_rejectsUnavailableEatery() {
        // Kiểm tra quán không công khai hoặc không tồn tại không trả dữ liệu chi tiết.
        assertThrows(ResourceNotFoundException.class, () -> service.getPublicEateryDetail(1L));
        verifyNoInteractions(reviewRepository);
    }

    @Test
    void provinces_usesApprovedProvinceQuery() {
        // Kiểm tra danh sách tỉnh lấy từ truy vấn dành riêng cho quán đã duyệt.
        when(eateryRepository.findDistinctApprovedEateryProvinces()).thenReturn(List.of("TP.HCM"));
        assertEquals(List.of("TP.HCM"), service.getPublicEateryProvinces());
    }

    @Test
    void publicList_normalizesFiltersAndKeepsFavoriteStatusPerViewer() {
        // Kiểm tra tìm kiếm và tỉnh được trim, danh mục giữ nguyên và tim được ghép theo người xem.
        var pageable = PageRequest.of(1, 6, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        var row = cardRow();
        when(eateryRepository.searchPublicEateryCards(EateryStatus.APPROVED, "pho", 2L, "TP.HCM", false, pageable))
                .thenReturn(new PageImpl<>(List.of(row), pageable, 7));
        when(favoriteRepository.findFavoriteEateryIds(EMAIL, List.of(1L))).thenReturn(List.of(1L));
        var result = service.getPublicEateries(" pho ", 2L, " TP.HCM ", "newest", 1, 6, EMAIL);
        assertTrue(result.content().getFirst().isFavorite());
        assertEquals(7, result.totalElements());
        assertEquals(2, result.totalPages());
        verifyNoInteractions(featuredEateryService);
    }

    @Test
    void publicList_guestSkipsFavoritesAndHighestRatedRequiresReviews() {
        // Kiểm tra khách không truy vấn yêu thích và sắp điểm có tiêu chí phụ ổn định.
        var pageable = PageRequest.of(0, 6, Sort.by(Sort.Order.desc("averageRating"), Sort.Order.desc("reviewCount"), Sort.Order.desc("id")));
        var row = cardRow();
        when(eateryRepository.searchPublicEateryCards(EateryStatus.APPROVED, "", null, "", true, pageable))
                .thenReturn(new PageImpl<>(List.of(row), pageable, 1));
        var result = service.getPublicEateries(null, null, null, "highestRated", 0, 6, null);
        assertFalse(result.content().getFirst().isFavorite());
        verifyNoInteractions(favoriteRepository, featuredEateryService);
    }

    @Test
    void publicList_emptyPageSkipsFavoriteQuery() {
        // Kiểm tra trang rỗng không tạo truy vấn yêu thích với danh sách ID rỗng.
        when(eateryRepository.searchPublicEateryCards(any(), anyString(), isNull(), anyString(), anyBoolean(), any()))
                .thenReturn(Page.empty(PageRequest.of(0, 6)));
        assertTrue(service.getPublicEateries(null, null, null, "newest", 0, 6, EMAIL).content().isEmpty());
        verifyNoInteractions(favoriteRepository);
    }

    @Test
    void featuredList_doesNotLeakFavoriteFlagsIntoSharedPage() {
        // Kiểm tra ghép tim cho từng người không sửa dữ liệu top ba dùng chung trong cache.
        var card = new EateryCardResponse(1L, "Phở", "Món Việt", new AddressResponse("1", "Phường", "TP.HCM"), "image", 4.5, 2, false);
        var common = new PageResponse<>(List.of(card), 0, 3, 1, 1);
        when(featuredEateryService.getFeaturedEateries()).thenReturn(common);
        when(favoriteRepository.findFavoriteEateryIds(EMAIL, List.of(1L))).thenReturn(List.of(1L));
        var first = service.getPublicEateries(null, null, null, "highestRated", 0, 3, EMAIL);
        var second = service.getPublicEateries(null, null, null, "highestRated", 0, 3, "other@example.com");
        var guest = service.getPublicEateries(null, null, null, "highestRated", 0, 3, null);
        assertTrue(first.content().getFirst().isFavorite());
        assertFalse(second.content().getFirst().isFavorite());
        assertFalse(common.content().getFirst().isFavorite());
        assertSame(common, guest);
        verifyNoInteractions(eateryRepository);
    }

    @ParameterizedTest
    @CsvSource({"pho,,0,3", ",TP.HCM,0,3", ",,1,3", ",,0,6"})
    void filteredOrPagedRequests_doNotUseTopThreeCache(String q, String province, int page, int size) {
        // Kiểm tra thay đổi từ khóa, tỉnh hoặc phân trang không dùng nhầm cache top ba.
        when(eateryRepository.searchPublicEateryCards(any(), anyString(), isNull(), anyString(), eq(true), any()))
                .thenReturn(Page.empty(PageRequest.of(page, size)));
        service.getPublicEateries(q, null, province, "highestRated", page, size, null);
        verifyNoInteractions(featuredEateryService);
    }

    @Test
    void categoryFilteredRequest_doesNotUseTopThreeCache() {
        // Kiểm tra lọc danh mục không lấy dữ liệu top ba của toàn bộ danh mục.
        when(eateryRepository.searchPublicEateryCards(eq(EateryStatus.APPROVED), eq(""), eq(2L), eq(""), eq(true), any()))
                .thenReturn(Page.empty(PageRequest.of(0, 3)));
        service.getPublicEateries(null, 2L, null, "highestRated", 0, 3, null);
        verifyNoInteractions(featuredEateryService);
    }

    @Test
    void getMyEateries_loadsAllPageImagesInSingleQuery() {
        // Kiểm tra danh sách quán của chủ tài khoản ghép ảnh bằng một truy vấn cho cả trang.
        Eatery first = eatery(EateryStatus.PENDING);
        Eatery second = eatery(EateryStatus.HIDDEN);
        second.setId(2L);
        var pageable = PageRequest.of(0, 6, Sort.Direction.DESC, "updatedAt", "id");
        when(eateryRepository.findMyEateries(EMAIL, null, pageable)).thenReturn(new PageImpl<>(List.of(first, second), pageable, 2));
        EateryImageProjection image = mock(EateryImageProjection.class);
        when(image.getEateryId()).thenReturn(2L);
        when(image.getId()).thenReturn(8L);
        when(imageRepository.findEateryImages(List.of(1L, 2L))).thenReturn(List.of(image));
        var result = service.getMyEateries(EMAIL, null, 0, 6);
        assertTrue(result.content().getFirst().images().isEmpty());
        assertEquals(8L, result.content().getLast().images().getFirst().id());
        assertEquals(2, result.totalElements());
        verify(imageRepository, times(1)).findEateryImages(anyList());
    }

    @Test
    void getMyEateries_emptyPageSkipsImages() {
        // Kiểm tra lọc trạng thái được truyền xuống repo và trang rỗng không gọi lấy ảnh.
        when(eateryRepository.findMyEateries(eq(EMAIL), eq(EateryStatus.PENDING), any()))
                .thenReturn(Page.empty(PageRequest.of(0, 6)));
        assertTrue(service.getMyEateries(EMAIL, EateryStatus.PENDING, 0, 6).content().isEmpty());
        verifyNoInteractions(imageRepository);
    }

    @Test
    void getMyEateryDetail_allowsOwnerToReadPendingEatery() {
        // Kiểm tra chủ quán xem được chi tiết riêng khi quán đang chờ duyệt.
        Eatery eatery = ownedEatery(EateryStatus.PENDING);
        var result = service.getMyEateryDetail(1L, EMAIL);
        assertEquals(eatery.getName(), result.name());
        assertEquals(EateryStatus.PENDING, result.status());
        assertEquals(3L, result.version());
    }

    @Test
    void ownerOperations_rejectUnknownOrForeignEatery() {
        // Kiểm tra mọi thao tác riêng tư đều dùng truy vấn kiểm tra quyền sở hữu.
        assertThrows(ResourceNotFoundException.class, () -> service.getMyEateryDetail(1L, EMAIL));
        assertThrows(ResourceNotFoundException.class, () -> service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of()), null, null));
        assertThrows(ResourceNotFoundException.class, () -> service.updateMyEateryVisibility(1L, EMAIL, new UpdateEateryVisibilityRequest(true, 3L)));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteMyEatery(1L, EMAIL));
        verifyNoInteractions(cloudinaryService, categoryRepository, eventPublisher);
    }

    @ParameterizedTest
    @EnumSource(value = EateryStatus.class, names = {"APPROVED", "HIDDEN", "REJECTED"})
    void updateMyEatery_onlyAllowsPendingStatus(EateryStatus status) {
        // Kiểm tra chỉ quán chờ duyệt được chỉnh sửa nội dung.
        ownedEatery(status);
        assertThrows(EateryConflictException.class, () -> service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of()), null, null));
        verifyNoInteractions(categoryRepository, cloudinaryService);
    }

    @Test
    void ownerUpdates_rejectStaleVersionBeforeMutation() {
        // Kiểm tra version cũ chặn cả sửa thông tin và thay đổi hiển thị.
        Eatery eatery = ownedEatery(EateryStatus.PENDING);
        assertThrows(EateryVersionConflictException.class, () -> service.updateMyEatery(1L, EMAIL, updateRequest(2L, List.of()), null, null));
        assertThrows(EateryVersionConflictException.class, () -> service.updateMyEateryVisibility(1L, EMAIL, new UpdateEateryVisibilityRequest(true, 2L)));
        assertEquals(EateryStatus.PENDING, eatery.getStatus());
        verify(eateryRepository, never()).saveAndFlush(any());
        verifyNoInteractions(cloudinaryService, eventPublisher);
    }

    @Test
    void updateMyEatery_rejectsMissingCategory() {
        // Kiểm tra danh mục bị xóa không được dùng khi cập nhật quán.
        ownedEatery(EateryStatus.PENDING);
        assertThrows(ResourceNotFoundException.class, () -> service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of()), null, null));
        verifyNoInteractions(cloudinaryService);
    }

    @Test
    void updateMyEatery_rejectsForeignImages() {
        // Kiểm tra không cho gỡ ảnh thuộc quán khác.
        editableEatery();
        assertThrows(InvalidImageException.class, () -> service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of(99L)), null, null));
        verifyNoInteractions(cloudinaryService);
    }

    @Test
    void updateMyEatery_requiresThumbnailAfterRemoval() {
        // Kiểm tra không thể xóa ảnh đại diện mà không tải ảnh thay thế.
        Eatery eatery = editableEatery();
        addImage(eatery, 7, ImageType.THUMBNAIL);
        assertThrows(InvalidImageException.class, () -> service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of(7L)), null, null));
        verifyNoInteractions(cloudinaryService);
    }

    @Test
    void updateMyEatery_enforcesSixTotalGalleryImages() {
        // Kiểm tra ảnh cũ giữ lại cộng ảnh mới không vượt sáu ảnh phụ.
        Eatery eatery = editableEatery();
        addImage(eatery, 7, ImageType.THUMBNAIL);
        for (long id = 10; id < 16; id++) addImage(eatery, id, ImageType.GALLERY);
        assertThrows(InvalidImageException.class, () -> service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of()), null, List.of(file())));
        verifyNoInteractions(cloudinaryService);
    }

    @Test
    void updateMyEatery_keepsExistingThumbnailWhenNotReplaced() {
        // Kiểm tra sửa nội dung giữ ảnh đại diện hiện có và chuẩn hóa thông tin địa chỉ.
        Eatery eatery = editableEatery();
        Image thumbnail = addImage(eatery, 7, ImageType.THUMBNAIL);
        when(eateryRepository.saveAndFlush(eatery)).thenReturn(eatery);
        var result = service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of()), null, null);
        assertEquals("Tên mới", result.name());
        assertEquals("12 Đường mới", result.address().street());
        assertEquals("Phường mới", result.address().ward());
        assertSame(thumbnail, eatery.getImages().getFirst());
        assertNotNull(eatery.getUpdatedAt());
        verify(cloudinaryService, never()).upload(any());
    }

    @Test
    void updateMyEatery_replacesThumbnailAndSelectedGalleryWithCleanup() {
        // Kiểm tra thay ảnh đại diện và ảnh phụ đúng quyền, liên kết và danh sách cleanup.
        Eatery eatery = editableEatery();
        Image oldThumbnail = addImage(eatery, 7, ImageType.THUMBNAIL);
        Image oldGallery = addImage(eatery, 8, ImageType.GALLERY);
        MultipartFile thumbnail = file();
        MultipartFile gallery = file();
        when(cloudinaryService.upload(thumbnail)).thenReturn(new CloudinaryUploadResult("https://image/thumb", "new-thumb"));
        when(cloudinaryService.upload(gallery)).thenReturn(new CloudinaryUploadResult("https://image/gallery", "new-gallery"));
        when(eateryRepository.saveAndFlush(eatery)).thenReturn(eatery);
        service.updateMyEatery(1L, EMAIL, updateRequest(3L, List.of(8L)), thumbnail, List.of(gallery));
        assertNull(oldThumbnail.getEatery());
        assertNull(oldGallery.getEatery());
        assertEquals(2, eatery.getImages().size());
        assertEquals(ImageType.THUMBNAIL, eatery.getImages().getFirst().getType());
        assertTrue(eatery.getImages().stream().allMatch(image -> image.getEatery() == eatery));
        verify(cloudinaryService).registerCommitCleanup(List.of("image-7", "image-8"));
        verify(cloudinaryService).registerRollbackCleanup(List.of("new-thumb", "new-gallery"));
    }

    @ParameterizedTest
    @CsvSource({"APPROVED,true,HIDDEN", "HIDDEN,false,APPROVED"})
    void visibility_allowsOnlyOwnerHideAndUnhide(EateryStatus from, boolean hidden, EateryStatus to) {
        // Kiểm tra chủ quán ẩn hoặc bỏ ẩn theo đúng chuyển trạng thái và làm mới cache.
        Eatery eatery = ownedEatery(from);
        when(eateryRepository.saveAndFlush(eatery)).thenReturn(eatery);
        var result = service.updateMyEateryVisibility(1L, EMAIL, new UpdateEateryVisibilityRequest(hidden, 3L));
        assertEquals(to, result.status());
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(DASHBOARD_EATERY_STATUSES, FEATURED_EATERIES)));
    }

    @ParameterizedTest
    @CsvSource({"PENDING,true", "PENDING,false", "REJECTED,true", "REJECTED,false", "APPROVED,false", "HIDDEN,true"})
    void visibility_rejectsInvalidTransitions(EateryStatus status, boolean hidden) {
        // Kiểm tra không thay đổi hiển thị ngoài hai chuyển trạng thái cho phép.
        Eatery eatery = ownedEatery(status);
        assertThrows(EateryConflictException.class, () -> service.updateMyEateryVisibility(1L, EMAIL, new UpdateEateryVisibilityRequest(hidden, 3L)));
        assertEquals(status, eatery.getStatus());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void visibility_failedSaveDoesNotPublishInvalidation() {
        // Kiểm tra lưu version bị xung đột không phát sự kiện cache thành công.
        Eatery eatery = ownedEatery(EateryStatus.APPROVED);
        when(eateryRepository.saveAndFlush(eatery)).thenThrow(new OptimisticLockingFailureException("conflict"));
        assertThrows(OptimisticLockingFailureException.class, () -> service.updateMyEateryVisibility(1L, EMAIL, new UpdateEateryVisibilityRequest(true, 3L)));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void deleteMyEatery_allowsReviewsAndCollectsAllImageIds() {
        // Kiểm tra xóa quán có review và thu thập cả ảnh quán lẫn ảnh review để dọn sau commit.
        Eatery eatery = ownedEatery(EateryStatus.APPROVED);
        addImage(eatery, 7, ImageType.THUMBNAIL);
        Review review = Review.builder().reviewID(9L).build();
        review.getImages().add(Image.builder().publicId("review-image").build());
        eatery.getReviews().add(review);
        service.deleteMyEatery(1L, EMAIL);
        verify(cloudinaryService).registerCommitCleanup(List.of("image-7", "review-image"));
        var order = inOrder(eateryRepository, eventPublisher);
        order.verify(eateryRepository).delete(eatery);
        order.verify(eateryRepository).flush();
        order.verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(DASHBOARD_EATERY_STATUSES, DASHBOARD_POSTS, FEATURED_EATERIES)));
        verify(cloudinaryService, never()).deleteUploadedImages(any());
    }

    @Test
    void deleteMyEatery_flushFailureDoesNotPublishInvalidation() {
        // Kiểm tra xóa DB thất bại không phát sự kiện làm mới cache.
        ownedEatery(EateryStatus.PENDING);
        doThrow(new IllegalStateException("database failed")).when(eateryRepository).flush();
        assertThrows(IllegalStateException.class, () -> service.deleteMyEatery(1L, EMAIL));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void createEatery_setsPendingOwnerAddressAndImageRelationships() {
        // Kiểm tra đăng quán luôn ở trạng thái chờ duyệt với chủ quán, địa chỉ và liên kết ảnh đầy đủ.
        Eatery template = eatery(EateryStatus.PENDING);
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(template.getOwner()));
        when(categoryRepository.findById(2L)).thenReturn(Optional.of(template.getCategory()));
        MultipartFile thumbnail = file();
        when(cloudinaryService.upload(thumbnail)).thenReturn(new CloudinaryUploadResult("https://image/thumb", "new-thumb"));
        when(eateryRepository.save(any())).thenAnswer(call -> {
            Eatery saved = call.getArgument(0);
            saved.setId(1L);
            return saved;
        });
        var result = service.createEatery(createRequest(), thumbnail, null, EMAIL);
        assertEquals(EateryStatus.PENDING, result.status());
        ArgumentCaptor<Eatery> saved = ArgumentCaptor.forClass(Eatery.class);
        verify(eateryRepository).save(saved.capture());
        assertSame(template.getOwner(), saved.getValue().getOwner());
        assertEquals("TP.HCM", saved.getValue().getAddress().getProvince());
        assertEquals(1, saved.getValue().getImages().size());
        assertSame(saved.getValue(), saved.getValue().getImages().getFirst().getEatery());
        verify(cloudinaryService).registerRollbackCleanup(List.of("new-thumb"));
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(DASHBOARD_EATERY_STATUSES, DASHBOARD_POSTS)));
    }

    @Test
    void createEatery_validatesImagesBeforeLookingUpOwner() {
        // Kiểm tra ảnh đại diện không hợp lệ bị chặn trước truy vấn và upload.
        doThrow(new InvalidImageException("missing thumbnail")).when(imageValidator).validateThumbnail(null);
        assertThrows(InvalidImageException.class, () -> service.createEatery(createRequest(), null, null, EMAIL));
        verifyNoInteractions(userRepository, categoryRepository, cloudinaryService, eventPublisher);
    }

    @Test
    void createEatery_rejectsMissingOwnerAndCategoryBeforeUploading() {
        // Kiểm tra không đăng quán nếu thiếu chủ quán hoặc danh mục.
        assertThrows(UsernameNotFoundException.class, () -> service.createEatery(createRequest(), file(), null, EMAIL));
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(eatery(EateryStatus.PENDING).getOwner()));
        assertThrows(ResourceNotFoundException.class, () -> service.createEatery(createRequest(), file(), null, EMAIL));
        verifyNoInteractions(cloudinaryService, eventPublisher);
    }

    @Test
    void statusCounts_includesZeroForMissingStatuses() {
        // Kiểm tra bộ đếm luôn đủ bốn trạng thái dù DB chỉ có một nhóm.
        EateryStatusCount row = mock(EateryStatusCount.class);
        when(row.getStatus()).thenReturn(EateryStatus.APPROVED);
        when(row.getCounts()).thenReturn(5L);
        when(eateryRepository.countEateriesByStatus()).thenReturn(List.of(row));
        var counts = service.getEateryCountsByStatus();
        assertEquals(EateryStatus.values().length, counts.size());
        assertEquals(5L, counts.get(EateryStatus.APPROVED));
        assertEquals(0L, counts.get(EateryStatus.PENDING));
        assertEquals(0L, counts.get(EateryStatus.HIDDEN));
        assertEquals(0L, counts.get(EateryStatus.REJECTED));
    }

    private Eatery eatery(EateryStatus status) {
        return Eatery.builder().id(1L).version(3L).name("Phở").phoneContact("0901234567").content("Nội dung quán ăn")
                .status(status).category(Category.builder().id(2L).name("Món Việt").build())
                .owner(User.builder().id(3L).fullName("An").account(Account.builder().email(EMAIL).build()).build())
                .address(Address.builder().street("12 Đường cũ").ward("Phường cũ").province("TP.HCM").build())
                .createdAt(Instant.parse("2026-01-01T00:00:00Z")).build();
    }

    private Eatery ownedEatery(EateryStatus status) {
        Eatery eatery = eatery(status);
        when(eateryRepository.findMyEateryDetail(1L, EMAIL)).thenReturn(Optional.of(eatery));
        return eatery;
    }

    private Eatery editableEatery() {
        Eatery eatery = ownedEatery(EateryStatus.PENDING);
        when(categoryRepository.findById(2L)).thenReturn(Optional.of(eatery.getCategory()));
        return eatery;
    }

    private Image addImage(Eatery eatery, long id, ImageType type) {
        Image image = Image.builder().id(id).publicId("image-" + id).url("https://image/" + id).type(type).eatery(eatery).build();
        eatery.getImages().add(image);
        return image;
    }

    private EateryCardProjection cardRow() {
        EateryCardProjection row = mock(EateryCardProjection.class);
        when(row.getId()).thenReturn(1L);
        when(row.getAverageRating()).thenReturn(4.25);
        when(row.getReviewCount()).thenReturn(2L);
        return row;
    }

    private UpdateMyEateryRequest updateRequest(Long version, List<Long> removed) {
        return new UpdateMyEateryRequest(" Tên mới ", "0901234567", 2L, "Nội dung quán mới",
                new AddressRequest(" 12 Đường mới ", " Phường mới ", " TP.HCM "), version, removed);
    }

    private CreateEateryRequest createRequest() {
        return new CreateEateryRequest("Phở", "0901234567", 2L, "Nội dung quán ăn", new AddressRequest("12 Đường", "Phường", "TP.HCM"));
    }

    private MultipartFile file() {
        return new MockMultipartFile("image", "photo.png", "image/png", new byte[]{1});
    }
}
