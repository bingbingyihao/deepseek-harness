package com.deepseek.harness.business.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import com.deepseek.harness.business.service.ObjectStorageService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * 附件下载的响应头安全约束。
 *
 * <p>对象的 Content-Type 由上传方决定（客户端可控），若原样透传并内联渲染，
 * 上传 HTML 即可在与应用同源的上下文里执行脚本，进而调用 /api/v1/** 提权。
 */
@ExtendWith(MockitoExtension.class)
class AttachmentControllerTest {

    @Mock
    private ObjectStorageService objectStorageService;

    @InjectMocks
    private AttachmentController controller;

    private void stub(String contentType) {
        when(objectStorageService.open("attachments/x"))
                .thenReturn(new ObjectStorageService.ObjectRef(
                        new ByteArrayInputStream("<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8)),
                        25,
                        contentType));
    }

    @Test
    @DisplayName("HTML 附件必须强制下载且禁止 MIME 嗅探——防止同源 XSS")
    void htmlAttachmentIsForcedDownload() {
        stub("text/html");
        ResponseEntity<InputStreamResource> response = controller.download("attachments/x");

        assertEquals(MediaType.APPLICATION_OCTET_STREAM, response.getHeaders().getContentType());
        assertEquals("attachment", response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
        assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
    }

    @Test
    @DisplayName("未知/缺失 Content-Type 一律按八位字节流下载")
    void unknownTypeFallsBackToOctetStream() {
        stub("application/x-msdownload");
        ResponseEntity<InputStreamResource> response = controller.download("attachments/x");

        assertEquals(MediaType.APPLICATION_OCTET_STREAM, response.getHeaders().getContentType());
        assertEquals("attachment", response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION));
        assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
    }

    @Test
    @DisplayName("白名单图片可内联预览，但仍不允许嗅探")
    void safeImageStaysInline() {
        stub("image/png");
        ResponseEntity<InputStreamResource> response = controller.download("attachments/x");

        assertEquals(MediaType.IMAGE_PNG, response.getHeaders().getContentType());
        assertTrue(response.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION) == null);
        assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
    }

    @Test
    @DisplayName("带 charset 参数的 Content-Type 也能正确归一到白名单")
    void typeWithParametersIsNormalized() {
        stub("image/jpeg; charset=binary");
        ResponseEntity<InputStreamResource> response = controller.download("attachments/x");

        assertEquals(MediaType.IMAGE_JPEG, response.getHeaders().getContentType());
    }
}
