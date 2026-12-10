package ute.phuc.quanngon.service.impl;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ute.phuc.quanngon.config.OtpProperties;
import ute.phuc.quanngon.dto.Request.*;
import ute.phuc.quanngon.entity.*;
import ute.phuc.quanngon.enums.Role;
import ute.phuc.quanngon.event.CacheInvalidationEvent;
import ute.phuc.quanngon.exception.*;
import ute.phuc.quanngon.repository.*;
import ute.phuc.quanngon.security.CustomUserDetails;
import ute.phuc.quanngon.security.JwtService;
import ute.phuc.quanngon.service.*;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ute.phuc.quanngon.config.RedisCacheConfig.DASHBOARD_USERS;

@ExtendWith(MockitoExtension.class)
class AuthServiceImplTest {
    private static final String EMAIL = "user@example.com";
    @Mock private AuthenticationManager authenticationManager;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private UserRepository userRepository;
    @Mock private JwtService jwtService;
    @Mock private RefreshTokenRepository refreshTokenRepository;
    @Mock private AccountRepository accountRepository;
    @Mock private OtpService otpService;
    @Mock private OtpProperties otpProperties;
    @Mock private EmailService emailService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private AsyncTaskExecutor applicationTaskExecutor;
    @Mock private AuthRateLimitService authRateLimitService;
    @InjectMocks private AuthServiceImpl service;
    private Account account;
    private User user;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;

    @BeforeEach
    void setUp() {
        account = Account.builder().id(2L).email(EMAIL).password("old-hash").role(Role.USER)
                .active(true).emailVerified(true).sessionVersion(3).build();
        user = User.builder().id(1L).fullName("Nguyễn Văn An").account(account).build();
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
        ReflectionTestUtils.setField(service, "accessTokenExpirationsMs", 900_000L);
        ReflectionTestUtils.setField(service, "refreshTokenExpirationsMs", 604_800_000L);
        ReflectionTestUtils.setField(service, "cookieSecure", true);
        ReflectionTestUtils.setField(service, "cookieSameSite", "Lax");
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
        MDC.clear();
    }

    @Test
    void login_createsNewSessionAndIssuesCookiesOnlyAfterCommit() {
        // Kiểm tra đăng nhập tăng phiên, thay refresh token và chỉ cấp cookie sau commit.
        authenticatedAccount();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(user));
        when(jwtService.generateAccessToken(1L, EMAIL, Role.USER, 4)).thenReturn("new-access");
        when(jwtService.generateRefreshToken(1L, EMAIL, Role.USER, 4)).thenReturn("new-refresh");
        Instant before = Instant.now();
        var result = service.login(new LoginRequest("  " + EMAIL + "  ", "password"), response);
        assertEquals(1L, result.userId());
        assertEquals(4, account.getSessionVersion());
        assertTrue(response.getHeaders("Set-Cookie").isEmpty());
        ArgumentCaptor<RefreshToken> token = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(token.capture());
        assertSame(account, token.getValue().getAccount());
        assertEquals("new-refresh", token.getValue().getRefreshToken());
        assertFalse(token.getValue().getExpiryDate().isBefore(before.plusMillis(604_800_000L)));
        var order = inOrder(accountRepository, refreshTokenRepository);
        order.verify(accountRepository).save(account);
        order.verify(refreshTokenRepository).deleteByAccountId(2L);
        order.verify(refreshTokenRepository).save(any());
        ArgumentCaptor<Authentication> authentication = ArgumentCaptor.forClass(Authentication.class);
        verify(authenticationManager).authenticate(authentication.capture());
        assertEquals(EMAIL, authentication.getValue().getName());
        commit();
        assertEquals(2, response.getHeaders("Set-Cookie").size());
        assertTrue(response.getHeaders("Set-Cookie").stream().anyMatch(c -> c.contains("access_token=new-access") && c.contains("Max-Age=900") && c.contains("Path=/;")));
        assertTrue(response.getHeaders("Set-Cookie").stream().anyMatch(c -> c.contains("refresh_token=new-refresh") && c.contains("Path=/api/auth") && c.contains("Max-Age=604800")));
        assertTrue(response.getHeaders("Set-Cookie").stream().allMatch(c -> c.contains("Secure") && c.contains("HttpOnly") && c.contains("SameSite=Lax")));
    }

    @Test
    void login_wrongCredentialsDoesNotWriteOrIssueTokens() {
        // Kiểm tra sai thông tin đăng nhập trả thông báo chung và không thay đổi phiên.
        when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("internal details"));
        var error = assertThrows(BadCredentialsException.class, () -> service.login(new LoginRequest(EMAIL, "wrong"), response));
        assertEquals("Tài khoản hoặc mật khẩu không chính xác!", error.getMessage());
        verifyNoInteractions(accountRepository, refreshTokenRepository, jwtService);
        assertTrue(response.getHeaders("Set-Cookie").isEmpty());
    }

    @Test
    void login_blocksDisabledAccount() {
        // Kiểm tra tài khoản khóa không được cấp token dù xác thực mật khẩu thành công.
        authenticatedAccount();
        account.setActive(false);
        assertThrows(DisabledException.class, () -> service.login(new LoginRequest(EMAIL, "password"), response));
        verifyNoInteractions(jwtService, refreshTokenRepository, accountRepository);
    }

    @Test
    void login_blocksUnverifiedEmail() {
        // Kiểm tra tài khoản chưa xác thực email không được tạo phiên.
        authenticatedAccount();
        account.setEmailVerified(false);
        assertThrows(EmailNotVerifiedException.class, () -> service.login(new LoginRequest(EMAIL, "password"), response));
        verifyNoInteractions(jwtService, refreshTokenRepository, accountRepository);
    }

    @Test
    void login_blocksMissingProfile() {
        // Kiểm tra account thiếu hồ sơ không được cấp token.
        authenticatedAccount();
        assertThrows(BadCredentialsException.class, () -> service.login(new LoginRequest(EMAIL, "password"), response));
        verifyNoInteractions(jwtService, refreshTokenRepository);
    }

    @Test
    void login_rollbackDoesNotIssueCookies() {
        // Kiểm tra transaction đăng nhập rollback không gửi cookie tới trình duyệt.
        authenticatedAccount();
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(user));
        service.login(new LoginRequest(EMAIL, "password"), response);
        rollback();
        assertTrue(response.getHeaders("Set-Cookie").isEmpty());
    }

    @Test
    void me_mapsAuthenticatedProfileAndRejectsMissingUser() {
        // Kiểm tra lấy hồ sơ đúng danh tính và trả lỗi khi hồ sơ không tồn tại.
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(user));
        var result = service.me(authentication());
        assertEquals(EMAIL, result.email());
        assertEquals("Nguyễn Văn An", result.fullName());
        assertEquals(Role.USER, result.role());
        assertThrows(UsernameNotFoundException.class,
                () -> service.me(new UsernamePasswordAuthenticationToken("missing@example.com", "")));
    }

    @Test
    void changePassword_checksCurrentPasswordBeforeConfirmation() {
        // Kiểm tra mật khẩu hiện tại sai được báo trước lỗi xác nhận mật khẩu mới.
        existingAccount();
        var failure = assertThrows(InvalidPasswordException.class, () -> service.changePassword(authentication(),
                new ChangePasswordRequest("wrong", "new-password", "different"), response));
        assertEquals("Mật khẩu hiện tại không chính xác", failure.getMessage());
        assertEquals("old-hash", account.getPassword());
        verify(accountRepository, never()).save(any());
        verifyNoInteractions(refreshTokenRepository);
    }

    @Test
    void changePassword_rejectsReusingCurrentPassword() {
        // Kiểm tra không cho đặt mật khẩu mới trùng mật khẩu hiện tại.
        existingAccount();
        when(passwordEncoder.matches("same-password", "old-hash")).thenReturn(true);
        assertThrows(InvalidPasswordException.class, () -> service.changePassword(authentication(),
                new ChangePasswordRequest("same-password", "same-password", "same-password"), response));
        verify(accountRepository, never()).save(any());
    }

    @Test
    void changePassword_rejectsMismatchedConfirmation() {
        // Kiểm tra xác nhận sai không lưu mật khẩu và không thu hồi token.
        existingAccount();
        when(passwordEncoder.matches("old-password", "old-hash")).thenReturn(true);
        assertThrows(PasswordMismatchException.class, () -> service.changePassword(authentication(),
                new ChangePasswordRequest("old-password", "new-password", "different"), response));
        verify(accountRepository, never()).save(any());
        verifyNoInteractions(refreshTokenRepository);
    }

    @Test
    void changePassword_encodesPasswordAndInvalidatesSessionAfterCommit() {
        // Kiểm tra đổi mật khẩu tăng phiên và chỉ xóa cookie sau khi DB commit.
        existingAccount();
        when(passwordEncoder.matches("old-password", "old-hash")).thenReturn(true);
        when(passwordEncoder.encode("new-password")).thenReturn("new-hash");
        service.changePassword(authentication(), new ChangePasswordRequest("old-password", "new-password", "new-password"), response);
        assertEquals("new-hash", account.getPassword());
        assertEquals(4, account.getSessionVersion());
        verify(refreshTokenRepository).deleteByAccountId(2L);
        assertTrue(response.getHeaders("Set-Cookie").isEmpty());
        commit();
        assertEquals(2, response.getHeaders("Set-Cookie").size());
        assertTrue(response.getHeaders("Set-Cookie").stream().allMatch(c -> c.contains("Max-Age=0")));
    }

    @Test
    void changePassword_rejectsMissingOrDisabledAccount() {
        // Kiểm tra phiên không tồn tại hoặc account khóa không được đổi mật khẩu.
        assertThrows(BadCredentialsException.class, () -> service.changePassword(authentication(),
                new ChangePasswordRequest("old", "new", "new"), response));
        existingAccount();
        account.setActive(false);
        assertThrows(DisabledException.class, () -> service.changePassword(authentication(),
                new ChangePasswordRequest("old", "new", "new"), response));
        verifyNoInteractions(passwordEncoder, refreshTokenRepository);
    }

    @Test
    void refresh_onlyIssuesAccessCookieAfterCommitAndKeepsVersion() {
        // Kiểm tra refresh chỉ cấp access mới và giữ nguyên refresh token cùng version.
        validRefresh(3L);
        when(userRepository.findByAccountEmail(EMAIL)).thenReturn(Optional.of(user));
        when(jwtService.generateAccessToken(1L, EMAIL, Role.USER, 3)).thenReturn("renewed-access");
        service.refresh(request, response);
        assertTrue(response.getHeaders("Set-Cookie").isEmpty());
        commit();
        assertEquals(1, response.getHeaders("Set-Cookie").size());
        assertTrue(response.getHeader("Set-Cookie").contains("access_token=renewed-access"));
        assertEquals(3, account.getSessionVersion());
        verify(jwtService, never()).generateRefreshToken(anyLong(), anyString(), any(), anyLong());
        verify(refreshTokenRepository, never()).save(any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void refresh_rejectsMissingCookie(String cookie) {
        // Kiểm tra thiếu refresh cookie không truy vấn DB hay cấp token.
        when(jwtService.getTokenFromCookie(request, "refresh_token")).thenReturn(cookie);
        assertThrows(BadCredentialsException.class, () -> service.refresh(request, response));
        verifyNoInteractions(refreshTokenRepository, userRepository);
    }

    @Test
    void refresh_rejectsInvalidSignature() {
        // Kiểm tra JWT refresh không hợp lệ được chuyển thành lỗi đăng nhập.
        when(jwtService.getTokenFromCookie(request, "refresh_token")).thenReturn("invalid");
        when(jwtService.extractClaims("invalid", false)).thenThrow(new JwtException("invalid signature"));
        assertThrows(BadCredentialsException.class, () -> service.refresh(request, response));
        verifyNoInteractions(refreshTokenRepository);
    }

    @Test
    void refresh_rejectsMalformedSessionClaims() {
        // Kiểm tra refresh token thiếu email hoặc version không được đọc bản ghi DB.
        when(jwtService.getTokenFromCookie(request, "refresh_token")).thenReturn("refresh");
        Claims claims = mock(Claims.class);
        when(jwtService.extractClaims("refresh", false)).thenReturn(claims);
        assertThrows(BadCredentialsException.class, () -> service.refresh(request, response));
        verifyNoInteractions(refreshTokenRepository);
    }

    @Test
    void refresh_rejectsMissingStoredToken() {
        // Kiểm tra token đã bị xóa khỏi DB không được dùng để cấp access.
        refreshClaims(3L);
        assertThrows(BadCredentialsException.class, () -> service.refresh(request, response));
        verifyNoInteractions(userRepository);
    }

    @Test
    void refresh_rejectsExpiredDatabaseToken() {
        // Kiểm tra hạn token trong DB đã hết thì không cấp access dù chữ ký hợp lệ.
        refreshClaims(3L);
        when(refreshTokenRepository.findByRefreshToken("refresh")).thenReturn(Optional.of(
                RefreshToken.builder().account(account).expiryDate(Instant.now().minusSeconds(1)).build()));
        assertThrows(BadCredentialsException.class, () -> service.refresh(request, response));
        verifyNoInteractions(userRepository);
    }

    @Test
    void refresh_rejectsPreviousSession() {
        // Kiểm tra refresh token phiên trước không gia hạn được phiên hiện tại.
        validRefresh(2L);
        assertThrows(BadCredentialsException.class, () -> service.refresh(request, response));
        verifyNoInteractions(userRepository);
        assertTrue(response.getHeaders("Set-Cookie").isEmpty());
    }

    @Test
    void refresh_rejectsEmailMismatchAndDisabledAccount() {
        // Kiểm tra account khóa hoặc email khác claim không được gia hạn phiên.
        validRefresh(3L);
        account.setActive(false);
        assertThrows(DisabledException.class, () -> service.refresh(request, response));
        account.setActive(true);
        account.setEmail("other@example.com");
        assertThrows(BadCredentialsException.class, () -> service.refresh(request, response));
        verifyNoInteractions(userRepository);
    }

    @Test
    void logout_revokesMatchingSessionAndClearsCookiesAfterCommit() {
        // Kiểm tra đăng xuất chỉ thu hồi phiên trùng version và xóa cookie sau commit.
        refreshClaims(3L);
        existingAccount();
        service.logout(request, response);
        assertEquals(4, account.getSessionVersion());
        verify(refreshTokenRepository).deleteByAccountId(2L);
        assertTrue(response.getHeaders("Set-Cookie").isEmpty());
        commit();
        assertEquals(2, response.getHeaders("Set-Cookie").size());
    }

    @Test
    void logout_staleSessionDoesNotRevokeNewLogin() {
        // Kiểm tra đăng xuất từ thiết bị cũ không vô hiệu hóa phiên đăng nhập mới.
        refreshClaims(2L);
        existingAccount();
        service.logout(request, response);
        assertEquals(3, account.getSessionVersion());
        verify(accountRepository, never()).save(any());
        verifyNoInteractions(refreshTokenRepository);
        commit();
        assertEquals(2, response.getHeaders("Set-Cookie").size());
    }

    @Test
    void logout_fallsBackToAccessTokenWhenRefreshIsInvalid() {
        // Kiểm tra refresh token lỗi vẫn cho đăng xuất bằng access token hợp lệ.
        when(jwtService.getTokenFromCookie(request, "refresh_token")).thenReturn("invalid");
        when(jwtService.extractClaims("invalid", false)).thenThrow(new JwtException("expired"));
        when(jwtService.getTokenFromCookie(request, "access_token")).thenReturn("access");
        Claims accessClaims = claims(3L);
        when(jwtService.extractClaims("access", true)).thenReturn(accessClaims);
        existingAccount();
        service.logout(request, response);
        assertEquals(4, account.getSessionVersion());
        verify(refreshTokenRepository).deleteByAccountId(2L);
    }

    @Test
    void logout_withoutTokensStillClearsBrowserCookies() {
        // Kiểm tra đăng xuất không token vẫn xóa cookie mà không thay đổi DB.
        service.logout(request, response);
        commit();
        assertEquals(2, response.getHeaders("Set-Cookie").size());
        verifyNoInteractions(accountRepository, refreshTokenRepository);
    }

    @Test
    void register_createsUnverifiedUserAndSendsOtp() {
        // Kiểm tra đăng ký lưu mật khẩu băm, gắn hồ sơ và gửi OTP đúng email.
        when(passwordEncoder.encode("password")).thenReturn("hash");
        when(otpService.generateOtp()).thenReturn("123456");
        when(otpProperties.getExpirationSeconds()).thenReturn(300L);
        var result = service.register(new RegisterRequest("An", "  " + EMAIL + "  ", "password", "password"));
        ArgumentCaptor<Account> saved = ArgumentCaptor.forClass(Account.class);
        verify(accountRepository).save(saved.capture());
        assertEquals("hash", saved.getValue().getPassword());
        assertEquals(Role.USER, saved.getValue().getRole());
        assertTrue(saved.getValue().getActive());
        assertFalse(saved.getValue().getEmailVerified());
        assertSame(saved.getValue(), saved.getValue().getUser().getAccount());
        assertEquals(EMAIL, result.email());
        assertEquals(300, result.expiresIn());
        verify(otpService).saveOtp(EMAIL, "123456");
        verify(emailService).sendOtpMail(EMAIL, "123456");
    }

    @Test
    void register_rejectsDuplicateEmailAndMismatchedPassword() {
        // Kiểm tra email trùng hoặc mật khẩu xác nhận sai không tạo tài khoản.
        when(accountRepository.existsByEmail(EMAIL)).thenReturn(true, false);
        assertThrows(EmailAlreadyExistsException.class, () -> service.register(new RegisterRequest("An", EMAIL, "password", "password")));
        assertThrows(PasswordMismatchException.class, () -> service.register(new RegisterRequest("An", EMAIL, "password", "different")));
        verify(accountRepository, never()).save(any());
        verifyNoInteractions(otpService, emailService);
    }

    @Test
    void register_mailFailureCleansOtpOnlyOnRollback() {
        // Kiểm tra gửi mail đăng ký lỗi giữ callback dọn OTP khi transaction rollback.
        doThrow(new IllegalStateException("mail unavailable")).when(emailService).sendOtpMail(eq(EMAIL), any());
        assertThrows(IllegalStateException.class, () -> service.register(new RegisterRequest("An", EMAIL, "password", "password")));
        verify(otpService, never()).deleteOtp(anyString());
        rollback();
        verify(otpService).deleteOtp(EMAIL);
    }

    @Test
    void verifyOtp_marksEmailVerifiedAndDeletesOtpOnlyAfterCommit() {
        // Kiểm tra xác thực lưu trạng thái email trước khi xóa OTP và làm mới thống kê.
        existingAccount();
        account.setEmailVerified(false);
        when(otpService.verifyOtp(EMAIL, "123456")).thenReturn(true);
        service.verifyOtp(new VerifyOtpRequest(EMAIL, "123456"));
        assertTrue(account.getEmailVerified());
        verify(accountRepository).save(account);
        verify(otpService, never()).deleteOtp(anyString());
        verify(eventPublisher).publishEvent(new CacheInvalidationEvent(Set.of(DASHBOARD_USERS)));
        commit();
        verify(otpService).deleteOtp(EMAIL);
    }

    @Test
    void verifyOtp_rejectsWrongCodeWithoutChangingAccount() {
        // Kiểm tra OTP sai không xác thực email hoặc xóa mã hiện tại.
        existingAccount();
        account.setEmailVerified(false);
        assertThrows(InvalidOtpException.class, () -> service.verifyOtp(new VerifyOtpRequest(EMAIL, "wrong")));
        assertFalse(account.getEmailVerified());
        verify(accountRepository, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void resendOtp_sendsNewCodeToUnverifiedAccount() {
        // Kiểm tra gửi lại OTP chỉ lưu và gửi mã mới cho email chưa xác thực.
        existingAccount();
        account.setEmailVerified(false);
        when(otpService.generateOtp()).thenReturn("654321");
        service.resendOtp(new ResendOtpRequest(EMAIL));
        verify(otpService).saveOtp(EMAIL, "654321");
        verify(emailService).sendOtpMail(EMAIL, "654321");
    }

    @Test
    void resendOtp_cleansFailedCodeAndPreservesMailFailure() {
        // Kiểm tra gửi lại mail lỗi sẽ dọn OTP vừa tạo nhưng giữ lỗi gốc dù Redis dọn lỗi.
        existingAccount();
        account.setEmailVerified(false);
        var failure = new IllegalStateException("mail unavailable");
        doThrow(failure).when(emailService).sendOtpMail(eq(EMAIL), any());
        doThrow(new DataAccessResourceFailureException("redis unavailable")).when(otpService).deleteOtp(EMAIL);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> service.resendOtp(new ResendOtpRequest(EMAIL))));
        verify(otpService).deleteOtp(EMAIL);
    }

    @Test
    void registrationOtp_blocksAlreadyVerifiedDisabledAndMissingAccounts() {
        // Kiểm tra chỉ account hoạt động chưa xác thực mới được dùng luồng OTP đăng ký.
        assertThrows(InvalidOtpException.class, () -> service.verifyOtp(new VerifyOtpRequest(EMAIL, "123456")));
        existingAccount();
        assertThrows(InvalidOtpException.class, () -> service.resendOtp(new ResendOtpRequest(EMAIL)));
        account.setActive(false);
        assertThrows(DisabledException.class, () -> service.verifyOtp(new VerifyOtpRequest(EMAIL, "123456")));
        verifyNoInteractions(otpService, emailService);
    }

    @ParameterizedTest
    @CsvSource({"0,false", "200,true"})
    void resetOtpStatus_returnsOtpLifetimeAndResendWait(long ttl, boolean active) {
        // Kiểm tra trạng thái mã cũ và thời gian gửi lại được trả riêng để FE tiếp tục đúng luồng.
        existingAccount();
        when(otpService.getPasswordResetOtpExpiresIn(EMAIL)).thenReturn(ttl);
        when(authRateLimitService.getPasswordResetOtpResendAfterSeconds(EMAIL, "ip")).thenReturn(45L);
        var result = service.getPasswordResetOtpStatus(new ForgotPasswordRequest(EMAIL), "ip");
        assertEquals(active, result.otpActive());
        assertEquals(ttl, result.expiresIn());
        assertEquals(45, result.resendAfterSeconds());
        verifyNoInteractions(emailService, applicationTaskExecutor);
    }

    @Test
    void forgotPassword_schedulesMailAndPropagatesRequestIdOnlyInsideTask() {
        // Kiểm tra mail chạy qua executor và request ID được gắn rồi dọn trong tác vụ nền.
        existingAccount();
        when(otpService.generateOtp()).thenReturn("123456");
        when(otpService.savePasswordResetOtp(EMAIL, "123456")).thenReturn("otp-hash");
        MDC.put("requestId", "test-request");
        service.forgotPassword(new ForgotPasswordRequest(EMAIL));
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(applicationTaskExecutor).execute(task.capture());
        verifyNoInteractions(emailService);
        MDC.clear();
        doAnswer(call -> {
            assertEquals("test-request", MDC.get("requestId"));
            return null;
        }).when(emailService).sendPasswordResetOtpMail(EMAIL, "123456");
        task.getValue().run();
        verify(emailService).sendPasswordResetOtpMail(EMAIL, "123456");
        assertNull(MDC.get("requestId"));
    }

    @Test
    void forgotPassword_failedMailDeletesOnlyHashCreatedByTask() {
        // Kiểm tra gửi mail nền thất bại chỉ dọn đúng OTP vừa tạo và không ném lỗi ra executor.
        existingAccount();
        when(otpService.generateOtp()).thenReturn("123456");
        when(otpService.savePasswordResetOtp(EMAIL, "123456")).thenReturn("otp-hash");
        doThrow(new IllegalStateException("mail unavailable")).when(emailService).sendPasswordResetOtpMail(EMAIL, "123456");
        service.forgotPassword(new ForgotPasswordRequest(EMAIL));
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(applicationTaskExecutor).execute(task.capture());
        assertDoesNotThrow(task.getValue()::run);
        verify(otpService).deletePasswordResetOtp(EMAIL, "otp-hash");
        assertNull(MDC.get("requestId"));
    }

    @Test
    void resetPassword_consumesOtpEncodesPasswordAndRevokesPreviousSession() {
        // Kiểm tra đặt lại mật khẩu dùng OTP một lần và vô hiệu hóa phiên đăng nhập cũ.
        existingAccount();
        when(otpService.consumePasswordResetOtp(EMAIL, "123456")).thenReturn(true);
        when(passwordEncoder.encode("new-password")).thenReturn("new-hash");
        service.resetPassword(new ResetPasswordRequest(EMAIL, "123456", "new-password", "new-password"));
        assertEquals("new-hash", account.getPassword());
        assertEquals(4, account.getSessionVersion());
        verify(accountRepository).save(account);
        verify(refreshTokenRepository).deleteByAccountId(2L);
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
    }

    @Test
    void resetPassword_doesNotConsumeOtpIfConfirmationMismatches() {
        // Kiểm tra xác nhận mật khẩu sai không làm mất OTP còn hiệu lực.
        assertThrows(PasswordMismatchException.class,
                () -> service.resetPassword(new ResetPasswordRequest(EMAIL, "123456", "new-password", "different")));
        verifyNoInteractions(otpService, accountRepository, passwordEncoder, refreshTokenRepository);
    }

    @Test
    void resetPassword_invalidOtpDoesNotChangePasswordOrSession() {
        // Kiểm tra OTP sai không đổi mật khẩu hay thu hồi phiên.
        existingAccount();
        assertThrows(InvalidOtpException.class,
                () -> service.resetPassword(new ResetPasswordRequest(EMAIL, "wrong", "new-password", "new-password")));
        assertEquals("old-hash", account.getPassword());
        assertEquals(3, account.getSessionVersion());
        verifyNoInteractions(passwordEncoder, refreshTokenRepository);
        verify(accountRepository, never()).save(any());
    }

    @Test
    void passwordRecovery_reportsAccountErrorsInsteadOfOtpErrors() {
        // Kiểm tra email không tồn tại, account khóa và email chưa xác thực trả đúng loại lỗi.
        var forgot = new ForgotPasswordRequest(EMAIL);
        var reset = new ResetPasswordRequest(EMAIL, "123456", "new-password", "new-password");
        assertThrows(ResourceNotFoundException.class, () -> service.forgotPassword(forgot));
        assertThrows(ResourceNotFoundException.class, () -> service.resetPassword(reset));
        existingAccount();
        account.setActive(false);
        assertThrows(DisabledException.class, () -> service.forgotPassword(forgot));
        assertThrows(DisabledException.class, () -> service.getPasswordResetOtpStatus(forgot, "ip"));
        account.setActive(true);
        account.setEmailVerified(false);
        assertThrows(EmailNotVerifiedException.class, () -> service.forgotPassword(forgot));
        assertThrows(EmailNotVerifiedException.class, () -> service.resetPassword(reset));
        verifyNoInteractions(otpService, applicationTaskExecutor, passwordEncoder);
    }

    private void existingAccount() {
        when(accountRepository.findByEmail(EMAIL)).thenReturn(Optional.of(account));
    }

    private void authenticatedAccount() {
        when(authenticationManager.authenticate(any())).thenReturn(
                new UsernamePasswordAuthenticationToken(new CustomUserDetails(account), "password"));
    }

    private Authentication authentication() {
        return new UsernamePasswordAuthenticationToken(EMAIL, "");
    }

    private Claims claims(Long version) {
        Claims claims = mock(Claims.class);
        when(claims.getSubject()).thenReturn(EMAIL);
        when(claims.get("sessionVersion", Long.class)).thenReturn(version);
        return claims;
    }

    private void refreshClaims(Long version) {
        when(jwtService.getTokenFromCookie(request, "refresh_token")).thenReturn("refresh");
        Claims refreshClaims = claims(version);
        when(jwtService.extractClaims("refresh", false)).thenReturn(refreshClaims);
    }

    private void validRefresh(Long version) {
        refreshClaims(version);
        when(refreshTokenRepository.findByRefreshToken("refresh")).thenReturn(Optional.of(
                RefreshToken.builder().account(account).expiryDate(Instant.now().plusSeconds(3600)).build()));
    }

    private void commit() {
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
    }

    private void rollback() {
        TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    }
}
