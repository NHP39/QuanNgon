package ute.phuc.quanngon.service.impl;

import com.cloudinary.Cloudinary;
import com.cloudinary.Uploader;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CloudinaryServiceImplTest {
    @Mock private Cloudinary cloudinary;
    @Mock private Uploader uploader;
    @InjectMocks private CloudinaryServiceImpl service;

    @BeforeEach
    void setUp() {
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    @Test
    void upload_returnsSecureUrlAndPublicId() throws IOException {
        // Kiểm tra upload dùng thư mục quanngon và trả đúng URL HTTPS cùng public ID.
        when(cloudinary.uploader()).thenReturn(uploader);
        byte[] bytes = {1, 2};
        when(uploader.upload(eq(bytes), eq(Map.of("folder", "quanngon", "resource_type", "image"))))
                .thenReturn(Map.of("secure_url", "https://images.example/photo", "public_id", "quanngon/photo"));
        var result = service.upload(new MockMultipartFile("image", bytes));
        assertEquals("https://images.example/photo", result.imageUrl());
        assertEquals("quanngon/photo", result.publicId());
    }

    @Test
    void upload_preservesIOExceptionAsCause() throws IOException {
        // Kiểm tra lỗi upload được chuyển thành lỗi ứng dụng và giữ nguyên nguyên nhân.
        when(cloudinary.uploader()).thenReturn(uploader);
        IOException failure = new IOException("upload unavailable");
        when(uploader.upload(any(byte[].class), anyMap())).thenThrow(failure);
        var thrown = assertThrows(RuntimeException.class, () -> service.upload(new MockMultipartFile("image", new byte[]{1})));
        assertSame(failure, thrown.getCause());
    }

    @Test
    void deleteUploadedImages_continuesAfterIndividualFailure() throws IOException {
        // Kiểm tra lỗi xóa một ảnh không ngăn dọn những ảnh tiếp theo.
        when(cloudinary.uploader()).thenReturn(uploader);
        when(uploader.destroy("first", Map.of())).thenThrow(new IOException("unavailable"));
        when(uploader.destroy("second", Map.of())).thenThrow(new IllegalStateException("unavailable"));
        assertDoesNotThrow(() -> service.deleteUploadedImages(List.of("first", "second", "third")));
        verify(uploader).destroy("third", Map.of());
    }

    @Test
    void commitCleanup_usesSnapshotAndWaitsForCommit() throws IOException {
        // Kiểm tra ảnh cũ chỉ bị xóa sau commit và danh sách xóa được chụp tại lúc đăng ký.
        when(cloudinary.uploader()).thenReturn(uploader);
        var ids = new ArrayList<>(List.of("old"));
        service.registerCommitCleanup(ids);
        ids.add("do-not-delete");
        verifyNoInteractions(cloudinary);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        verify(uploader).destroy("old", Map.of());
        verify(uploader, never()).destroy("do-not-delete", Map.of());
    }

    @Test
    void rollbackCleanup_tracksUploadsAddedAfterRegistration() throws IOException {
        // Kiểm tra rollback dọn cả ảnh được thêm vào danh sách sau khi đăng ký callback.
        when(cloudinary.uploader()).thenReturn(uploader);
        var ids = new ArrayList<String>();
        service.registerRollbackCleanup(ids);
        ids.add("new-upload");
        verifyNoInteractions(cloudinary);
        TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verify(uploader).destroy("new-upload", Map.of());
    }

    @ParameterizedTest
    @ValueSource(ints = {TransactionSynchronization.STATUS_COMMITTED, TransactionSynchronization.STATUS_UNKNOWN})
    void rollbackCleanup_doesNotDeleteOnCommitOrUnknownOutcome(int status) {
        // Kiểm tra ảnh mới được giữ lại nếu transaction đã commit hoặc kết quả chưa rõ.
        service.registerRollbackCleanup(List.of("new-upload"));
        TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCompletion(status));
        verifyNoInteractions(cloudinary);
    }

    @Test
    void commitCleanup_doesNotDeleteOnRollback() {
        // Kiểm tra rollback không xóa các ảnh cũ đang được dữ liệu hiện tại sử dụng.
        service.registerCommitCleanup(List.of("old"));
        TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
        verifyNoInteractions(cloudinary);
    }

    @Test
    void emptyCommitCleanup_doesNotRegisterCallback() {
        // Kiểm tra không tạo callback thừa khi không có ảnh cần xóa.
        service.registerCommitCleanup(List.of());
        assertTrue(TransactionSynchronizationManager.getSynchronizations().isEmpty());
    }
}
