package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.OptimisticLockingFailureException;
import ute.phuc.quanngon.dto.Request.UpdateEateryStatusRequest;
import ute.phuc.quanngon.dto.Response.AdminEateryResponse;
import ute.phuc.quanngon.entity.Account;
import ute.phuc.quanngon.entity.Address;
import ute.phuc.quanngon.entity.Category;
import ute.phuc.quanngon.entity.Eatery;
import ute.phuc.quanngon.entity.User;
import ute.phuc.quanngon.enums.EateryStatus;
import ute.phuc.quanngon.event.CacheInvalidationEvent;
import ute.phuc.quanngon.exception.EateryVersionConflictException;
import ute.phuc.quanngon.exception.InvalidEateryStatusTransitionException;
import ute.phuc.quanngon.exception.InvalidRejectionReasonException;
import ute.phuc.quanngon.exception.ResourceNotFoundException;
import ute.phuc.quanngon.repository.CategoryRepository;
import ute.phuc.quanngon.repository.EateryRepository;
import ute.phuc.quanngon.repository.FavoriteRepository;
import ute.phuc.quanngon.repository.ImageRepository;
import ute.phuc.quanngon.repository.ReviewRepository;
import ute.phuc.quanngon.repository.UserRepository;
import ute.phuc.quanngon.service.CloudinaryService;
import ute.phuc.quanngon.service.FeaturedEateryService;
import ute.phuc.quanngon.validator.ImageValidator;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static ute.phuc.quanngon.config.RedisCacheConfig.DASHBOARD_EATERY_STATUSES;
import static ute.phuc.quanngon.config.RedisCacheConfig.FEATURED_EATERIES;

@ExtendWith(MockitoExtension.class)
class EateryServiceImplTest {

    private static final Long EATERY_ID = 1L;
    private static final Long CURRENT_VERSION = 3L;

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

    @InjectMocks
    private EateryServiceImpl eateryService;

    @ParameterizedTest(name = "Cho phép {0} -> {1}")
    @CsvSource({
            "PENDING, APPROVED",
            "REJECTED, APPROVED"
    })
    void updateEateryStatus_approvesAllowedTransitionsAndClearsReason(
            EateryStatus currentStatus, EateryStatus targetStatus) {
        // Kiểm tra duyệt quán hợp lệ, xóa lý do từ chối và phát sự kiện làm mới cache.
        Eatery eatery = createEatery(currentStatus);
        eatery.setRejectionReason("Thông tin cần bổ sung");
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.of(eatery));
        when(eateryRepository.saveAndFlush(eatery)).thenReturn(eatery);
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                targetStatus, "Lý do này không áp dụng khi duyệt", CURRENT_VERSION);

        AdminEateryResponse response = eateryService.updateEateryStatus(EATERY_ID, request);

        assertAll(
                () -> assertEquals(targetStatus, eatery.getStatus()),
                () -> assertNull(eatery.getRejectionReason()),
                () -> assertEquals(EATERY_ID, response.id()),
                () -> assertEquals(targetStatus, response.status()),
                () -> assertNull(response.rejectionReason()),
                () -> assertEquals(CURRENT_VERSION, response.version())
        );
        verify(eateryRepository).saveAndFlush(eatery);
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(
                Set.of(DASHBOARD_EATERY_STATUSES, FEATURED_EATERIES)));
    }

    @ParameterizedTest(name = "Chấp nhận lý do dài {0} ký tự sau khi trim")
    @ValueSource(ints = {10, 500})
    void updateEateryStatus_rejectsPendingEateryWithValidReason(int length) {
        // Kiểm tra từ chối quán với lý do hợp lệ sau khi loại khoảng trắng hai đầu.
        Eatery eatery = createEatery(EateryStatus.PENDING);
        String reason = "a".repeat(length);
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.of(eatery));
        when(eateryRepository.saveAndFlush(eatery)).thenReturn(eatery);
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                EateryStatus.REJECTED, "  " + reason + "  ", CURRENT_VERSION);

        AdminEateryResponse response = eateryService.updateEateryStatus(EATERY_ID, request);

        assertAll(
                () -> assertEquals(EateryStatus.REJECTED, eatery.getStatus()),
                () -> assertEquals(reason, eatery.getRejectionReason()),
                () -> assertEquals(EateryStatus.REJECTED, response.status()),
                () -> assertEquals(reason, response.rejectionReason())
        );
        verify(eateryRepository).saveAndFlush(eatery);
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(
                Set.of(DASHBOARD_EATERY_STATUSES, FEATURED_EATERIES)));
    }

    @ParameterizedTest(name = "Không cho phép {0} -> {1}")
    @CsvSource({
            "PENDING, PENDING",
            "PENDING, HIDDEN",
            "APPROVED, PENDING",
            "APPROVED, APPROVED",
            "APPROVED, REJECTED",
            "APPROVED, HIDDEN",
            "REJECTED, PENDING",
            "REJECTED, REJECTED",
            "REJECTED, HIDDEN",
            "HIDDEN, PENDING",
            "HIDDEN, APPROVED",
            "HIDDEN, REJECTED",
            "HIDDEN, HIDDEN"
    })
    void updateEateryStatus_throwsWhenTransitionIsNotAllowed(
            EateryStatus currentStatus, EateryStatus targetStatus) {
        // Kiểm tra chuyển trạng thái bị cấm không làm thay đổi hoặc lưu dữ liệu.
        Eatery eatery = createEatery(currentStatus);
        String previousReason = "Thông tin cần bổ sung";
        eatery.setRejectionReason(previousReason);
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.of(eatery));
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                targetStatus, "Lý do hợp lệ để kiểm tra", CURRENT_VERSION);

        assertThrows(InvalidEateryStatusTransitionException.class,
                () -> eateryService.updateEateryStatus(EATERY_ID, request));

        assertEquals(currentStatus, eatery.getStatus());
        assertEquals(previousReason, eatery.getRejectionReason());
        verify(eateryRepository, never()).saveAndFlush(any(Eatery.class));
        verifyNoInteractions(eventPublisher);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t\n", "123456789"})
    void updateEateryStatus_throwsWhenRejectionReasonIsMissingOrTooShort(String reason) {
        // Kiểm tra từ chối quán bị chặn khi thiếu lý do hoặc lý do quá ngắn.
        Eatery eatery = createEatery(EateryStatus.PENDING);
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.of(eatery));
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                EateryStatus.REJECTED, reason, CURRENT_VERSION);

        assertThrows(InvalidRejectionReasonException.class,
                () -> eateryService.updateEateryStatus(EATERY_ID, request));

        assertEquals(EateryStatus.PENDING, eatery.getStatus());
        assertNull(eatery.getRejectionReason());
        verify(eateryRepository, never()).saveAndFlush(any(Eatery.class));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void updateEateryStatus_throwsWhenRejectionReasonIsTooLong() {
        // Kiểm tra từ chối quán bị chặn khi lý do vượt quá 500 ký tự.
        Eatery eatery = createEatery(EateryStatus.PENDING);
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.of(eatery));
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                EateryStatus.REJECTED, "a".repeat(501), CURRENT_VERSION);

        assertThrows(InvalidRejectionReasonException.class,
                () -> eateryService.updateEateryStatus(EATERY_ID, request));

        assertEquals(EateryStatus.PENDING, eatery.getStatus());
        verify(eateryRepository, never()).saveAndFlush(any(Eatery.class));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void updateEateryStatus_throwsWhenEateryDoesNotExist() {
        // Kiểm tra báo lỗi khi không tìm thấy quán và không thực hiện cập nhật.
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.empty());
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                EateryStatus.APPROVED, null, CURRENT_VERSION);

        assertThrows(ResourceNotFoundException.class,
                () -> eateryService.updateEateryStatus(EATERY_ID, request));

        verify(eateryRepository, never()).saveAndFlush(any(Eatery.class));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void updateEateryStatus_throwsWhenVersionIsOutdated() {
        // Kiểm tra version cũ bị từ chối trước khi cập nhật quán.
        Eatery eatery = createEatery(EateryStatus.PENDING);
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.of(eatery));
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                EateryStatus.APPROVED, null, CURRENT_VERSION - 1);

        assertThrows(EateryVersionConflictException.class,
                () -> eateryService.updateEateryStatus(EATERY_ID, request));

        assertEquals(EateryStatus.PENDING, eatery.getStatus());
        assertEquals(CURRENT_VERSION, eatery.getVersion());
        verify(eateryRepository, never()).saveAndFlush(any(Eatery.class));
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void updateEateryStatus_doesNotPublishCacheEventWhenSavingFails() {
        // Kiểm tra lỗi lưu được truyền tiếp và không phát sự kiện làm mới cache.
        Eatery eatery = createEatery(EateryStatus.PENDING);
        OptimisticLockingFailureException failure =
                new OptimisticLockingFailureException("Concurrent update");
        when(eateryRepository.findById(EATERY_ID)).thenReturn(Optional.of(eatery));
        when(eateryRepository.saveAndFlush(eatery)).thenThrow(failure);
        UpdateEateryStatusRequest request = new UpdateEateryStatusRequest(
                EateryStatus.APPROVED, null, CURRENT_VERSION);

        OptimisticLockingFailureException thrown = assertThrows(
                OptimisticLockingFailureException.class,
                () -> eateryService.updateEateryStatus(EATERY_ID, request));

        assertSame(failure, thrown);
        verify(eateryRepository).saveAndFlush(eatery);
        verifyNoInteractions(eventPublisher);
    }

    private Eatery createEatery(EateryStatus status) {
        Account account = Account.builder().email("owner@example.test").build();
        User owner = User.builder().id(2L).fullName("Người chia sẻ").account(account).build();
        Category category = Category.builder().id(3L).name("Món Việt").build();
        Address address = Address.builder()
                .street("1 Võ Văn Ngân")
                .ward("Phường Thủ Đức")
                .province("TP. Hồ Chí Minh")
                .build();

        return Eatery.builder()
                .id(EATERY_ID)
                .version(CURRENT_VERSION)
                .name("Quán test")
                .status(status)
                .category(category)
                .address(address)
                .owner(owner)
                .createdAt(Instant.parse("2026-09-01T00:00:00Z"))
                .build();
    }
}
