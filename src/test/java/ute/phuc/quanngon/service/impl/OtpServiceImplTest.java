package ute.phuc.quanngon.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.crypto.password.PasswordEncoder;
import ute.phuc.quanngon.config.OtpProperties;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OtpServiceImplTest {
    private static final String EMAIL = "user@example.com";
    private static final String KEY = "password-reset:otp:" + EMAIL;
    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> values;
    @Mock private PasswordEncoder encoder;
    private OtpServiceImpl service;

    @BeforeEach
    void setUp() {
        OtpProperties properties = new OtpProperties();
        properties.setExpirationSeconds(300);
        service = new OtpServiceImpl(redis, properties, encoder);
    }

    @Test
    void generateOtp_returnsSixDigits() {
        // Kiểm tra OTP luôn gồm sáu chữ số, kể cả khi có số 0 đầu.
        for (int i = 0; i < 100; i++) {
            assertTrue(service.generateOtp().matches("\\d{6}"));
        }
        verifyNoInteractions(redis);
    }

    @Test
    void registrationOtp_usesOwnNamespaceAndConfiguredTtl() {
        // Kiểm tra OTP đăng ký lưu đúng khóa và thời hạn cấu hình.
        when(redis.opsForValue()).thenReturn(values);
        service.saveOtp(EMAIL, "123456");
        verify(values).set("register:otp:" + EMAIL, "123456", 300, TimeUnit.SECONDS);
        service.deleteOtp(EMAIL);
        verify(redis).delete("register:otp:" + EMAIL);
    }

    @Test
    void verifyRegistrationOtp_handlesMissingIncorrectAndMatchingCode() {
        // Kiểm tra chỉ OTP đăng ký trùng khớp mới được xác thực.
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("register:otp:" + EMAIL)).thenReturn(null, "654321", "123456");
        assertFalse(service.verifyOtp(EMAIL, "123456"));
        assertFalse(service.verifyOtp(EMAIL, "123456"));
        assertTrue(service.verifyOtp(EMAIL, "123456"));
    }

    @Test
    void savePasswordResetOtp_storesHashInsteadOfPlainCode() {
        // Kiểm tra mã đặt lại mật khẩu được băm và tách khỏi OTP đăng ký.
        when(redis.opsForValue()).thenReturn(values);
        when(encoder.encode("123456")).thenReturn("encoded-otp");
        assertEquals("encoded-otp", service.savePasswordResetOtp(EMAIL, "123456"));
        verify(values).set(KEY, "encoded-otp", 300, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @CsvSource({"-2,0", "-1,0", "0,1", "1,1", "150,150"})
    void resetOtpStatus_translatesRedisTtl(long ttl, long expected) {
        // Kiểm tra TTL âm là hết mã và TTL bằng 0 vẫn còn hiệu lực tối thiểu một giây.
        when(redis.getExpire(KEY, TimeUnit.SECONDS)).thenReturn(ttl);
        assertEquals(expected, service.getPasswordResetOtpExpiresIn(EMAIL));
    }

    @Test
    void resetOtpStatus_handlesNullTtl() {
        // Kiểm tra thiếu kết quả TTL không được coi là mã còn hiệu lực.
        when(redis.getExpire(KEY, TimeUnit.SECONDS)).thenReturn(null);
        assertEquals(0, service.getPasswordResetOtpExpiresIn(EMAIL));
    }

    @Test
    void consumeResetOtp_doesNotDeleteMissingOrIncorrectCode() {
        // Kiểm tra OTP sai hoặc hết hạn không chạy lệnh xóa.
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn(null, "hash");
        assertFalse(service.consumePasswordResetOtp(EMAIL, "123456"));
        assertFalse(service.consumePasswordResetOtp(EMAIL, "123456"));
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @ParameterizedTest
    @CsvSource({"1,true", "0,false"})
    void consumeResetOtp_requiresAtomicDeletionOfVerifiedHash(long deleted, boolean expected) {
        // Kiểm tra OTP chỉ dùng được khi lệnh xóa nguyên tử xác nhận đúng bản băm đã kiểm tra.
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KEY)).thenReturn("hash");
        when(encoder.matches("123456", "hash")).thenReturn(true);
        when(redis.execute(any(RedisScript.class), eq(List.of(KEY)), eq("hash"))).thenReturn(deleted);
        assertEquals(expected, service.consumePasswordResetOtp(EMAIL, "123456"));
    }

    @Test
    void deleteResetOtp_doesNotTreatNullResultAsSuccess() {
        // Kiểm tra lệnh xóa không có kết quả không được coi là đã dùng mã thành công.
        assertFalse(service.deletePasswordResetOtp(EMAIL, "hash"));
        verify(redis).execute(any(RedisScript.class), eq(List.of(KEY)), eq("hash"));
    }
}
