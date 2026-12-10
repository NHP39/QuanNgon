package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ute.phuc.quanngon.enums.EateryStatus;
import ute.phuc.quanngon.repository.*;
import ute.phuc.quanngon.service.EateryService;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DashboardServiceImplTest {
    @Mock private AccountRepository accountRepository;
    @Mock private EateryRepository eateryRepository;
    @Mock private EateryService eateryService;
    private final ZoneId zone = ZoneId.of("Asia/Ho_Chi_Minh");

    @ParameterizedTest
    @ValueSource(ints = {1, 7, 30})
    void registrationStatistics_fillsMissingDatesAndUsesConfiguredTimezone(int days) {
        // Kiểm tra khoảng ngày có tính hôm nay, múi giờ đúng và ngày thiếu được bổ sung số 0.
        LocalDate today = LocalDate.of(2026, 12, 10);
        var start = today.plusDays(1).minusDays(days);
        DailyRegistrationCount row = mock(DailyRegistrationCount.class);
        when(row.getRegistrationDate()).thenReturn(today);
        when(row.getRegistrationCount()).thenReturn(4L);
        when(accountRepository.countRegistrationsByDate(start.atStartOfDay(zone).toInstant(),
                today.plusDays(1).atStartOfDay(zone).toInstant(), zone.getId())).thenReturn(List.of(row));
        try (var dates = mockStatic(LocalDate.class, CALLS_REAL_METHODS)) {
            dates.when(() -> LocalDate.now(zone)).thenReturn(today);
            var result = service().getUserRegistrationStatistics(days);
            assertEquals(days, result.dailyRegistrations().size());
            assertEquals(start, result.dailyRegistrations().getFirst().registrationDate());
            assertEquals(today, result.dailyRegistrations().getLast().registrationDate());
            assertEquals(4, result.totalRegistrations());
            assertEquals(days - 1, result.dailyRegistrations().stream().filter(p -> p.registrationCount() == 0).count());
        }
    }

    @Test
    void postStatistics_fillsGapsAcrossYearBoundary() {
        // Kiểm tra thống kê bài đăng liên năm vẫn tăng dần và tính tổng đúng.
        LocalDate today = LocalDate.of(2027, 1, 2);
        LocalDate start = LocalDate.of(2026, 12, 31);
        DailyPostCount row = mock(DailyPostCount.class);
        when(row.getPostDate()).thenReturn(start);
        when(row.getPostCount()).thenReturn(3L);
        when(eateryRepository.countPostsByDate(start.atStartOfDay(zone).toInstant(),
                today.plusDays(1).atStartOfDay(zone).toInstant(), zone.getId())).thenReturn(List.of(row));
        try (var dates = mockStatic(LocalDate.class, CALLS_REAL_METHODS)) {
            dates.when(() -> LocalDate.now(zone)).thenReturn(today);
            var result = service().getPostStatistics(3);
            assertEquals(3, result.totalPosts());
            assertEquals(List.of(start, start.plusDays(1), today), result.dailyPosts().stream().map(p -> p.postDate()).toList());
            assertEquals(List.of(3L, 0L, 0L), result.dailyPosts().stream().map(p -> p.postCount()).toList());
        }
    }

    @Test
    void statistics_returnsZeroForEmptyPeriod() {
        // Kiểm tra kỳ không có dữ liệu vẫn trả đủ điểm biểu đồ với tổng bằng 0.
        when(accountRepository.countRegistrationsByDate(any(), any(), anyString())).thenReturn(List.of());
        when(eateryRepository.countPostsByDate(any(), any(), anyString())).thenReturn(List.of());
        assertEquals(0, service().getUserRegistrationStatistics(7).totalRegistrations());
        assertEquals(7, service().getPostStatistics(7).dailyPosts().size());
        assertEquals(0, service().getPostStatistics(7).totalPosts());
    }

    @Test
    void statusStatistics_reusesCountsWithoutExtraRepositoryQueries() {
        // Kiểm tra tổng số quán được tính từ bộ đếm trạng thái dùng chung.
        var counts = Map.of(EateryStatus.APPROVED, 4L, EateryStatus.PENDING, 2L,
                EateryStatus.HIDDEN, 1L, EateryStatus.REJECTED, 3L);
        when(eateryService.getEateryCountsByStatus()).thenReturn(counts);
        var result = service().getEateryStatusStatistics();
        assertEquals(10, result.totalEateries());
        assertEquals(counts, result.countsByStatus());
        verifyNoInteractions(accountRepository, eateryRepository);
    }

    @Test
    void cacheKey_separatesDateTimezoneAndPeriod() {
        // Kiểm tra khóa cache phân biệt ngày, múi giờ và số ngày thống kê.
        LocalDate today = LocalDate.of(2026, 12, 10);
        try (var dates = mockStatic(LocalDate.class, CALLS_REAL_METHODS)) {
            dates.when(() -> LocalDate.now(zone)).thenReturn(today);
            assertEquals("Asia/Ho_Chi_Minh:2026-12-10:7", service().statisticsCacheKey(7));
            assertNotEquals(service().statisticsCacheKey(7), service().statisticsCacheKey(30));
        }
    }

    private DashboardServiceImpl service() {
        return new DashboardServiceImpl(accountRepository, eateryRepository, eateryService, zone.getId());
    }
}
