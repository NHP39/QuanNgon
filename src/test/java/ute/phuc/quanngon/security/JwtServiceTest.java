package ute.phuc.quanngon.security;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import ute.phuc.quanngon.enums.Role;

import static org.junit.jupiter.api.Assertions.*;

class JwtServiceTest {
    private JwtService service;

    @BeforeEach
    void setUp() {
        service = new JwtService();
        ReflectionTestUtils.setField(service, "accessSecret", "a".repeat(64));
        ReflectionTestUtils.setField(service, "refreshSecret", "b".repeat(64));
        ReflectionTestUtils.setField(service, "accessTokenExpirationsMs", 900_000L);
        ReflectionTestUtils.setField(service, "refreshTokenExpirationsMs", 604_800_000L);
    }

    @Test
    void accessToken_roundTripsIdentityRoleVersionAndExpiration() {
        // Kiểm tra JWT thật giữ đúng danh tính, quyền, version và hạn access token.
        String token = service.generateAccessToken(1L, "user@example.com", Role.USER, 3);
        var claims = service.extractClaims(token, true);
        assertEquals("user@example.com", claims.getSubject());
        assertEquals(1L, claims.get("uid", Long.class));
        assertEquals("USER", claims.get("role", String.class));
        assertEquals(3L, claims.get("sessionVersion", Long.class));
        assertEquals(900_000L, claims.getExpiration().getTime() - claims.getIssuedAt().getTime());
    }

    @Test
    void refreshToken_usesOwnSecretAndLifetime() {
        // Kiểm tra refresh token dùng hạn riêng và không xác minh được bằng khóa access.
        String token = service.generateRefreshToken(1L, "user@example.com", Role.USER, 3);
        var claims = service.extractClaims(token, false);
        assertEquals(604_800_000L, claims.getExpiration().getTime() - claims.getIssuedAt().getTime());
        assertThrows(JwtException.class, () -> service.extractClaims(token, true));
    }

    @Test
    void accessToken_cannotBeUsedAsRefreshToken() {
        // Kiểm tra access token không thể thay refresh token do hai khóa ký khác nhau.
        String token = service.generateAccessToken(1L, "user@example.com", Role.USER, 3);
        assertThrows(JwtException.class, () -> service.extractClaims(token, false));
    }

    @Test
    void expiredToken_isRejected() {
        // Kiểm tra parser từ chối token đã hết hạn mà không cần chờ thời gian thật.
        ReflectionTestUtils.setField(service, "accessTokenExpirationsMs", -60_000L);
        String token = service.generateAccessToken(1L, "user@example.com", Role.USER, 3);
        assertThrows(ExpiredJwtException.class, () -> service.extractClaims(token, true));
    }

    @Test
    void malformedToken_isRejected() {
        // Kiểm tra chuỗi không đúng định dạng JWT bị từ chối.
        assertThrows(JwtException.class, () -> service.extractClaims("invalid.jwt.token", true));
    }

    @Test
    void cookieLookup_selectsOnlyRequestedCookie() {
        // Kiểm tra đọc token đúng tên cookie và trả null khi cookie không tồn tại.
        var request = new MockHttpServletRequest();
        assertNull(service.getTokenFromCookie(request, "access_token"));
        request.setCookies(new Cookie("refresh_token", "refresh"), new Cookie("access_token", "access"));
        assertEquals("access", service.getTokenFromCookie(request, "access_token"));
        assertEquals("refresh", service.getTokenFromCookie(request, "refresh_token"));
        assertNull(service.getTokenFromCookie(request, "other"));
    }
}
