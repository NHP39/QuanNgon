package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import ute.phuc.quanngon.dto.Request.UpdateUserInfoRequest;
import ute.phuc.quanngon.dto.Request.UpdateUserStatusRequest;
import ute.phuc.quanngon.entity.Account;
import ute.phuc.quanngon.entity.User;
import ute.phuc.quanngon.enums.Role;
import ute.phuc.quanngon.exception.ResourceNotFoundException;
import ute.phuc.quanngon.repository.*;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceImplTest {
    @Mock private UserRepository userRepository;
    @Mock private AccountRepository accountRepository;
    @Mock private RefreshTokenRepository refreshTokenRepository;
    @InjectMocks private UserServiceImpl service;

    @Test
    void updateUserInfo_trimsNameAndPreservesAccountFields() {
        // Kiểm tra cập nhật tên không làm thay đổi email và quyền tài khoản.
        User user = user();
        when(userRepository.findByAccountEmail("user@example.com")).thenReturn(Optional.of(user));
        when(userRepository.save(user)).thenReturn(user);
        var result = service.updateUserInfo(new UsernamePasswordAuthenticationToken("user@example.com", ""),
                new UpdateUserInfoRequest("  Nguyễn Văn An  "));
        assertEquals("Nguyễn Văn An", result.fullName());
        assertEquals("user@example.com", result.email());
        assertEquals(Role.USER, result.role());
        verifyNoInteractions(accountRepository, refreshTokenRepository);
    }

    @Test
    void updateUserInfo_rejectsMissingProfile() {
        // Kiểm tra cập nhật hồ sơ không tồn tại trả lỗi tìm kiếm.
        assertThrows(ResourceNotFoundException.class, () -> service.updateUserInfo(
                new UsernamePasswordAuthenticationToken("missing@example.com", ""), new UpdateUserInfoRequest("An")));
        verify(userRepository, never()).save(any());
    }

    @ParameterizedTest
    @CsvSource({"desc,DESC", "ASC,ASC"})
    void getAdminUsers_mapsSummaryAndOrdering(String direction, Sort.Direction expected) {
        // Kiểm tra bộ lọc người dùng, thứ tự ổn định và tổng số tài khoản khóa.
        var pageable = PageRequest.of(1, 6, Sort.by(expected, "account.createdAt", "id"));
        when(userRepository.searchUsers("An", false, pageable))
                .thenReturn(new PageImpl<>(List.of(user()), pageable, 7));
        AccountStatusCount counts = mock(AccountStatusCount.class);
        when(counts.getTotalAccounts()).thenReturn(10L);
        when(counts.getActiveAccounts()).thenReturn(7L);
        when(accountRepository.countAccountActive()).thenReturn(counts);
        var result = service.getAdminUsers("  An ", false, direction, 1, 6);
        assertEquals(7, result.totalElements());
        assertEquals(2, result.totalPages());
        assertEquals(10, result.summary().total());
        assertEquals(3, result.summary().locked());
        assertEquals("user@example.com", result.content().getFirst().email());
    }

    @Test
    void lockUser_revokesSessionsAndRefreshTokens() {
        // Kiểm tra khóa người dùng tăng version và xóa refresh token cũ.
        User user = user();
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        var result = service.updateUserStatus(1L, new UpdateUserStatusRequest(false));
        assertFalse(result.active());
        assertEquals(4, user.getAccount().getSessionVersion());
        verify(refreshTokenRepository).deleteByAccountId(2L);
        verify(accountRepository).save(user.getAccount());
    }

    @Test
    void unlockUser_preservesSessionVersion() {
        // Kiểm tra mở khóa không thu hồi thêm phiên đăng nhập.
        User user = user();
        user.getAccount().setActive(false);
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        assertTrue(service.updateUserStatus(1L, new UpdateUserStatusRequest(true)).active());
        assertEquals(3, user.getAccount().getSessionVersion());
        verifyNoInteractions(refreshTokenRepository);
    }

    @Test
    void updateUserStatus_doesNotAllowAdminOrMissingAccount() {
        // Kiểm tra chức năng quản lý người dùng không sửa tài khoản ADMIN hoặc hồ sơ thiếu account.
        User admin = user();
        admin.getAccount().setRole(Role.ADMIN);
        when(userRepository.findById(1L)).thenReturn(Optional.of(admin));
        when(userRepository.findById(2L)).thenReturn(Optional.of(new User()));
        assertThrows(ResourceNotFoundException.class, () -> service.updateUserStatus(1L, new UpdateUserStatusRequest(false)));
        assertThrows(ResourceNotFoundException.class, () -> service.updateUserStatus(2L, new UpdateUserStatusRequest(false)));
        assertThrows(ResourceNotFoundException.class, () -> service.updateUserStatus(3L, new UpdateUserStatusRequest(false)));
        verifyNoInteractions(accountRepository, refreshTokenRepository);
    }

    private User user() {
        Account account = Account.builder().id(2L).email("user@example.com").role(Role.USER)
                .active(true).emailVerified(true).sessionVersion(3).build();
        return User.builder().id(1L).fullName("An").account(account).build();
    }
}
