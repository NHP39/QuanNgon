package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import ute.phuc.quanngon.config.AuthRateLimitProperties;
import ute.phuc.quanngon.exception.TooManyRequestsException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthRateLimitServiceImplTest {
    private static final String EMAIL = "user@example.com";
    private static final String IP = "127.0.0.1";
    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> values;
    private final AuthRateLimitProperties properties = new AuthRateLimitProperties();
    private AuthRateLimitServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new AuthRateLimitServiceImpl(redis, properties);
    }

    @Test
    void disabledLimiter_neverCallsRedis() {
        // Kiểm tra toàn bộ giới hạn được bỏ qua khi tắt cấu hình.
        properties.setEnabled(false);
        service.checkLogin(EMAIL, IP);
        service.checkOtpSend(EMAIL, IP);
        service.checkOtpVerify(EMAIL, IP);
        service.checkPasswordResetOtpSend(EMAIL, IP);
        service.checkPasswordResetOtpVerify(EMAIL, IP);
        assertEquals(0, service.getPasswordResetOtpResendAfterSeconds(EMAIL, IP));
        verifyNoInteractions(redis);
    }

    @Test
    void login_consumesSeparateIpAndNormalizedEmailBuckets() throws Exception {
        // Kiểm tra đăng nhập giới hạn theo IP và email đã băm với ngưỡng cấu hình.
        allowCounters();
        service.checkLogin("  USER@EXAMPLE.COM  ", IP);
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("login:ip", IP))), eq("30"), eq("900"));
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("login:email", EMAIL))), eq("10"), eq("900"));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 90, -1})
    void exhaustedBucket_rejectsWithPositiveRetryAfter(long ttl) {
        // Kiểm tra vượt ngưỡng bị từ chối và thời gian thử lại luôn dương.
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString())).thenReturn(ttl);
        var failure = assertThrows(TooManyRequestsException.class, () -> service.checkLogin(EMAIL, IP));
        assertEquals(Math.max(1, ttl), failure.getRetryAfterSeconds());
        verify(redis, times(1)).execute(any(RedisScript.class), anyList(), anyString(), anyString());
    }

    @Test
    void missingCounterResult_failsInsteadOfBypassingLimit() {
        // Kiểm tra thiếu phản hồi Redis không âm thầm bỏ qua giới hạn đăng nhập.
        assertThrows(IllegalStateException.class, () -> service.checkLogin(EMAIL, IP));
    }

    @Test
    void otpSend_reservesCooldownAfterBothCounters() throws Exception {
        // Kiểm tra gửi OTP đăng ký kiểm tra cả hai bộ đếm rồi giữ thời gian chờ.
        allowCounters();
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), eq("1"), eq(Duration.ofSeconds(60)))).thenReturn(true);
        service.checkOtpSend(EMAIL, IP);
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("otp-send:ip", IP))), eq("20"), eq("3600"));
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("otp-send:email", EMAIL))), eq("5"), eq("3600"));
        verify(values).setIfAbsent(key("otp-cooldown:email", EMAIL), "1", Duration.ofSeconds(60));
    }

    @Test
    void otpSend_rejectsDuringCooldown() {
        // Kiểm tra chưa hết thời gian chờ không được gửi OTP tiếp.
        allowCounters();
        when(redis.opsForValue()).thenReturn(values);
        when(redis.getExpire(anyString())).thenReturn(35L);
        var failure = assertThrows(TooManyRequestsException.class, () -> service.checkOtpSend(EMAIL, IP));
        assertEquals(35, failure.getRetryAfterSeconds());
    }

    @ParameterizedTest
    @ValueSource(longs = {-2, -1, 0, 25})
    void resetOtpSend_usesFallbackForMissingCooldownTtl(long ttl) {
        // Kiểm tra OTP quên mật khẩu dùng thời gian cấu hình khi Redis không có TTL hợp lệ.
        allowCounters();
        when(redis.opsForValue()).thenReturn(values);
        when(redis.getExpire(anyString())).thenReturn(ttl);
        var failure = assertThrows(TooManyRequestsException.class, () -> service.checkPasswordResetOtpSend(EMAIL, IP));
        assertEquals(ttl < 0 ? 60 : Math.max(1, ttl), failure.getRetryAfterSeconds());
    }

    @Test
    void resetOtpSend_usesSeparateNamespace() throws Exception {
        // Kiểm tra OTP quên mật khẩu không dùng chung bộ đếm và cooldown với đăng ký.
        allowCounters();
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        service.checkPasswordResetOtpSend(EMAIL, IP);
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("password-reset-send:email", EMAIL))), eq("5"), eq("3600"));
        verify(values).setIfAbsent(key("password-reset-cooldown:email", EMAIL), "1", Duration.ofSeconds(60));
    }

    @Test
    void verification_usesIndependentBucketsForBothOtpFlows() throws Exception {
        // Kiểm tra xác thực OTP đăng ký và quên mật khẩu có giới hạn riêng.
        allowCounters();
        service.checkOtpVerify(EMAIL, IP);
        service.checkPasswordResetOtpVerify(EMAIL, IP);
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("otp-verify:email", EMAIL))), eq("5"), eq("300"));
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("password-reset-verify:email", EMAIL))), eq("5"), eq("300"));
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("otp-verify:ip", IP))), eq("30"), eq("300"));
        verify(redis).execute(any(RedisScript.class), eq(List.of(key("password-reset-verify:ip", IP))), eq("30"), eq("300"));
    }

    @Test
    void resendStatus_returnsLongestWaitAcrossCooldownEmailAndIp() throws Exception {
        // Kiểm tra thời gian gửi lại là giá trị lớn nhất của cooldown và hai giới hạn gửi.
        when(redis.opsForValue()).thenReturn(values);
        when(redis.getExpire(key("password-reset-cooldown:email", EMAIL), TimeUnit.SECONDS)).thenReturn(40L);
        when(values.get(key("password-reset-send:email", EMAIL))).thenReturn("5");
        when(values.get(key("password-reset-send:ip", IP))).thenReturn("20");
        when(redis.getExpire(key("password-reset-send:email", EMAIL), TimeUnit.SECONDS)).thenReturn(180L);
        when(redis.getExpire(key("password-reset-send:ip", IP), TimeUnit.SECONDS)).thenReturn(90L);
        assertEquals(180, service.getPasswordResetOtpResendAfterSeconds(EMAIL, IP));
    }

    @Test
    void resendStatus_ignoresCountersBelowLimitAndExpiredCooldown() throws Exception {
        // Kiểm tra bộ đếm dưới ngưỡng và cooldown hết hạn không ngăn gửi lại.
        when(redis.opsForValue()).thenReturn(values);
        when(redis.getExpire(key("password-reset-cooldown:email", EMAIL), TimeUnit.SECONDS)).thenReturn(-2L);
        when(values.get(key("password-reset-send:email", EMAIL))).thenReturn("4");
        assertEquals(0, service.getPasswordResetOtpResendAfterSeconds(EMAIL, IP));
        verify(redis, times(1)).getExpire(anyString(), eq(TimeUnit.SECONDS));
    }

    private void allowCounters() {
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString())).thenReturn(0L);
    }

    private String key(String bucket, String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.strip().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        return properties.getKeyPrefix() + bucket + ":" + HexFormat.of().formatHex(hash);
    }
}
