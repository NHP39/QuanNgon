package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import ute.phuc.quanngon.entity.User;
import ute.phuc.quanngon.exception.ResourceNotFoundException;
import ute.phuc.quanngon.repository.*;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FavoriteServiceImplTest {
    private static final String EMAIL = "user@example.com";
    @Mock private FavoriteRepository favoriteRepository;
    @Mock private UserRepository userRepository;
    @InjectMocks private FavoriteServiceImpl service;

    @Test
    void addFavorite_insertsWithoutRedundantAvailabilityQuery() {
        // Kiểm tra thêm yêu thích thành công không cần truy vấn xác nhận lần nữa.
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(User.builder().id(2L).build()));
        when(favoriteRepository.insertIfAbsent(2L, 1L)).thenReturn(1);
        service.addFavorite(1L, EMAIL);
        verify(favoriteRepository, never()).hasApprovedFavorite(anyLong(), anyLong());
    }

    @Test
    void addFavorite_isIdempotentForApprovedEatery() {
        // Kiểm tra thêm lại yêu thích đã có không gây lỗi.
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(User.builder().id(2L).build()));
        when(favoriteRepository.hasApprovedFavorite(2L, 1L)).thenReturn(true);
        assertDoesNotThrow(() -> service.addFavorite(1L, EMAIL));
    }

    @Test
    void addFavorite_rejectsUnavailableEatery() {
        // Kiểm tra quán không khả dụng không được thêm yêu thích.
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(User.builder().id(2L).build()));
        assertThrows(ResourceNotFoundException.class, () -> service.addFavorite(1L, EMAIL));
    }

    @Test
    void mutations_rejectMissingUser() {
        // Kiểm tra không thay đổi yêu thích nếu không tìm thấy người dùng.
        assertThrows(ResourceNotFoundException.class, () -> service.addFavorite(1L, EMAIL));
        assertThrows(ResourceNotFoundException.class, () -> service.removeFavorite(1L, EMAIL));
        verifyNoInteractions(favoriteRepository);
    }

    @Test
    void removeFavorite_deletesEvenWhenEateryIsHiddenOrAlreadyRemoved() {
        // Kiểm tra bỏ yêu thích không yêu cầu quán còn ở trạng thái đã duyệt.
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(User.builder().id(2L).build()));
        service.removeFavorite(1L, EMAIL);
        verify(favoriteRepository).deleteFavorite(2L, 1L);
        verifyNoMoreInteractions(favoriteRepository);
    }

    @Test
    void getMyFavorites_mapsAddressAndFavoriteFlagAndPagination() {
        // Kiểm tra card yêu thích có địa chỉ đầy đủ, tim bật và metadata đúng.
        EateryCardProjection row = mock(EateryCardProjection.class);
        when(row.getId()).thenReturn(1L);
        when(row.getStreet()).thenReturn("12 Lê Văn Việt");
        when(row.getWard()).thenReturn("Tăng Nhơn Phú");
        when(row.getProvince()).thenReturn("TP.HCM");
        when(row.getAverageRating()).thenReturn(4.25);
        when(row.getReviewCount()).thenReturn(2L);
        var pageable = PageRequest.of(1, 6);
        when(favoriteRepository.findFavoriteCards(EMAIL, pageable))
                .thenReturn(new PageImpl<>(List.of(row), pageable, 7));
        var result = service.getMyFavorites(EMAIL, 1, 6);
        var card = result.content().getFirst();
        assertTrue(card.isFavorite());
        assertEquals("Tăng Nhơn Phú", card.address().ward());
        assertEquals("TP.HCM", card.address().province());
        assertEquals(4.25, card.averageRating());
        assertEquals(7, result.totalElements());
        assertEquals(2, result.totalPages());
        assertEquals(1, result.page());
    }

    @Test
    void getMyFavorites_returnsEmptyPage() {
        // Kiểm tra danh sách yêu thích rỗng vẫn giữ kích thước trang yêu cầu.
        when(favoriteRepository.findFavoriteCards(EMAIL, PageRequest.of(0, 6)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 6), 0));
        var result = service.getMyFavorites(EMAIL, 0, 6);
        assertTrue(result.content().isEmpty());
        assertEquals(0, result.totalElements());
        assertEquals(6, result.size());
    }
}
