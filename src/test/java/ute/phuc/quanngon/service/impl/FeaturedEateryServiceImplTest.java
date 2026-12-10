package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.*;
import ute.phuc.quanngon.enums.EateryStatus;
import ute.phuc.quanngon.repository.*;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FeaturedEateryServiceImplTest {
    @Mock private EateryRepository eateryRepository;
    @InjectMocks private FeaturedEateryServiceImpl service;

    @Test
    void featuredQuery_usesThreeApprovedReviewedEateriesAndStableOrdering() {
        // Kiểm tra top ba chỉ lấy quán đã duyệt có review và tim mặc định tắt trong dữ liệu chung.
        var ordering = Sort.by(Sort.Order.desc("averageRating"), Sort.Order.desc("reviewCount"), Sort.Order.desc("id"));
        var pageable = PageRequest.of(0, 3, ordering);
        EateryCardProjection row = mock(EateryCardProjection.class);
        when(row.getId()).thenReturn(1L);
        when(row.getAverageRating()).thenReturn(4.5);
        when(row.getReviewCount()).thenReturn(3L);
        when(row.getWard()).thenReturn("Phường");
        when(row.getProvince()).thenReturn("TP.HCM");
        when(eateryRepository.searchPublicEateryCards(EateryStatus.APPROVED, "", null, "", true, pageable))
                .thenReturn(new PageImpl<>(List.of(row), pageable, 4));
        var result = service.getFeaturedEateries();
        assertEquals(3, result.size());
        assertEquals(4, result.totalElements());
        assertEquals(2, result.totalPages());
        assertEquals("TP.HCM", result.content().getFirst().address().province());
        assertFalse(result.content().getFirst().isFavorite());
    }

    @Test
    void featuredQuery_handlesNoReviewedEateries() {
        // Kiểm tra không có quán được đánh giá thì top ba trả trang rỗng hợp lệ.
        when(eateryRepository.searchPublicEateryCards(any(), anyString(), isNull(), anyString(), eq(true), any()))
                .thenReturn(Page.empty(PageRequest.of(0, 3)));
        var result = service.getFeaturedEateries();
        assertTrue(result.content().isEmpty());
        assertEquals(0, result.totalElements());
    }
}
