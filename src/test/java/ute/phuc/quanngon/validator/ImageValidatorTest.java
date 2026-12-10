package ute.phuc.quanngon.validator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;
import ute.phuc.quanngon.exception.InvalidImageException;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ImageValidatorTest {
    private final ImageValidator validator = new ImageValidator();

    @ParameterizedTest
    @ValueSource(strings = {"image/jpeg", "image/png", "image/webp"})
    void acceptsSupportedTypesAtMaximumSize(String type) {
        // Kiểm tra cả ba định dạng hỗ trợ được nhận tại biên 2 MB.
        MultipartFile image = new MockMultipartFile("image", "photo", type, new byte[2 * 1024 * 1024]);
        assertDoesNotThrow(() -> validator.validateThumbnail(image));
    }

    @Test
    void rejectsMissingAndEmptyThumbnail() {
        // Kiểm tra ảnh đại diện bắt buộc có nội dung.
        assertThrows(InvalidImageException.class, () -> validator.validateThumbnail(null));
        assertThrows(InvalidImageException.class, () -> validator.validateThumbnail(new MockMultipartFile("image", new byte[0])));
    }

    @Test
    void rejectsOversizedImage() {
        // Kiểm tra ảnh vượt 2 MB dù chỉ một byte cũng bị từ chối.
        var image = new MockMultipartFile("image", "photo.png", "image/png", new byte[2 * 1024 * 1024 + 1]);
        assertThrows(InvalidImageException.class, () -> validator.validateThumbnail(image));
    }

    @ParameterizedTest
    @ValueSource(strings = {"image/gif", "application/pdf", "text/plain", ""})
    void rejectsUnsupportedType(String type) {
        // Kiểm tra các định dạng không hỗ trợ bị chặn trước upload.
        var image = new MockMultipartFile("image", "photo", type, new byte[]{1});
        assertThrows(InvalidImageException.class, () -> validator.validateThumbnail(image));
    }

    @Test
    void optionalImages_acceptNullAndEmptyLists() {
        // Kiểm tra ảnh phụ và ảnh đánh giá đều không bắt buộc.
        assertDoesNotThrow(() -> validator.validateGallery(null));
        assertDoesNotThrow(() -> validator.validateGallery(List.of()));
        assertDoesNotThrow(() -> validator.validateReviewImages(null));
        assertDoesNotThrow(() -> validator.validateReviewImages(List.of()));
    }

    @Test
    void gallery_enforcesSixImageLimit() {
        // Kiểm tra gallery chấp nhận sáu ảnh và từ chối ảnh thứ bảy.
        assertDoesNotThrow(() -> validator.validateGallery(Collections.nCopies(6, image())));
        assertThrows(InvalidImageException.class, () -> validator.validateGallery(Collections.nCopies(7, image())));
    }

    @Test
    void review_enforcesFourImageLimit() {
        // Kiểm tra đánh giá chấp nhận bốn ảnh và từ chối ảnh thứ năm.
        assertDoesNotThrow(() -> validator.validateReviewImages(Collections.nCopies(4, image())));
        assertThrows(InvalidImageException.class, () -> validator.validateReviewImages(Collections.nCopies(5, image())));
    }

    @Test
    void optionalLists_stillValidateEveryImage() {
        // Kiểm tra danh sách đúng số lượng vẫn bị chặn nếu có một ảnh rỗng.
        var images = List.of(image(), new MockMultipartFile("image", new byte[0]));
        assertThrows(InvalidImageException.class, () -> validator.validateGallery(images));
        assertThrows(InvalidImageException.class, () -> validator.validateReviewImages(images));
    }

    private MultipartFile image() {
        return new MockMultipartFile("image", "photo.png", "image/png", new byte[]{1});
    }
}
