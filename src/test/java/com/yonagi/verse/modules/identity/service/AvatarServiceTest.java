package com.yonagi.verse.modules.identity.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.yonagi.verse.common.convention.exception.ClientException;
import com.yonagi.verse.common.convention.exception.ServerException;
import com.yonagi.verse.modules.identity.api.UserErrorCodeEnum;
import com.yonagi.verse.modules.identity.infra.entity.UserDO;
import com.yonagi.verse.modules.identity.infra.mapper.UserMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link AvatarService} 的 MIME 归一化、空值与大小边界防御以及 DB 更新未命中时的 S3 孤儿清理。
 */
class AvatarServiceTest {

    private final S3Client s3Client = mock(S3Client.class);
    private final UserMapper userMapper = mock(UserMapper.class);
    private AvatarService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), "avatar-service-test"),
                UserDO.class);
    }

    @BeforeEach
    void setUp() {
        service = new AvatarService(s3Client, userMapper);
        ReflectionTestUtils.setField(service, "bucket", "verse");
        ReflectionTestUtils.setField(service, "baseUrl", "https://cdn.example.test");
    }

    @Test
    void rejectsNullEmptyMissingOrInvalidContentTypeWithoutNpe() {
        ClientException nullFile = assertThrows(ClientException.class, () -> service.uploadAvatar(1L, null));
        assertEquals(UserErrorCodeEnum.AVATAR_TYPE_INVALID.code(), nullFile.getErrorCode());

        MockMultipartFile empty = new MockMultipartFile("file", "a.png", "image/png", new byte[0]);
        ClientException emptyEx = assertThrows(ClientException.class, () -> service.uploadAvatar(1L, empty));
        assertEquals(UserErrorCodeEnum.AVATAR_TYPE_INVALID.code(), emptyEx.getErrorCode());

        MockMultipartFile nullType = new MockMultipartFile("file", "a.png", null, new byte[] {1, 2});
        ClientException nullTypeEx = assertThrows(ClientException.class, () -> service.uploadAvatar(1L, nullType));
        assertEquals(UserErrorCodeEnum.AVATAR_TYPE_INVALID.code(), nullTypeEx.getErrorCode());

        MockMultipartFile malformedType = new MockMultipartFile(
                "file", "a.png", "not-a-valid-media-type", new byte[] {1, 2});
        ClientException malformedEx = assertThrows(
                ClientException.class, () -> service.uploadAvatar(1L, malformedType));
        assertEquals(UserErrorCodeEnum.AVATAR_TYPE_INVALID.code(), malformedEx.getErrorCode());

        MockMultipartFile disallowedType = new MockMultipartFile("file", "a.gif", "image/gif", new byte[] {1, 2});
        ClientException disallowedEx = assertThrows(
                ClientException.class, () -> service.uploadAvatar(1L, disallowedType));
        assertEquals(UserErrorCodeEnum.AVATAR_TYPE_INVALID.code(), disallowedEx.getErrorCode());

        verifyNoInteractions(s3Client, userMapper);
    }

    @Test
    void rejectsOversizedAvatarBeforeProcessing() {
        byte[] overLimit = new byte[(5 * 1024 * 1024) + 1];
        MockMultipartFile large = new MockMultipartFile("file", "big.png", "image/png", overLimit);

        ClientException ex = assertThrows(ClientException.class, () -> service.uploadAvatar(1L, large));
        assertEquals(UserErrorCodeEnum.AVATAR_SIZE_EXCEED.code(), ex.getErrorCode());
        verifyNoInteractions(s3Client, userMapper);
    }

    @Test
    void acceptsNormalizedContentTypeAndPersistsWebpAvatar() throws Exception {
        MockMultipartFile png = new MockMultipartFile(
                "file", "avatar.png", "IMAGE/PNG; charset=binary", createPng(64, 64));
        when(userMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        String url = service.uploadAvatar(7L, png);

        assertTrue(url.startsWith("https://cdn.example.test/verse/avatars/7/"));
        assertTrue(url.endsWith(".webp"));
        ArgumentCaptor<PutObjectRequest> putCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3Client).putObject(putCaptor.capture(), any(RequestBody.class));
        assertEquals("verse", putCaptor.getValue().bucket());
        assertEquals("image/webp", putCaptor.getValue().contentType());
    }

    @Test
    void deletesUploadedS3ObjectWhenDatabaseUpdateAffectsNoActiveUser() throws Exception {
        MockMultipartFile png = new MockMultipartFile("file", "avatar.png", "image/png", createPng(32, 32));
        when(userMapper.update(isNull(), any(Wrapper.class))).thenReturn(0);

        ServerException ex = assertThrows(ServerException.class, () -> service.uploadAvatar(7L, png));

        assertEquals(UserErrorCodeEnum.AVATAR_UPLOAD_ERROR.code(), ex.getErrorCode());
        ArgumentCaptor<PutObjectRequest> putCaptor = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<DeleteObjectRequest> deleteCaptor = ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3Client).putObject(putCaptor.capture(), any(RequestBody.class));
        verify(s3Client).deleteObject(deleteCaptor.capture());
        assertEquals(putCaptor.getValue().key(), deleteCaptor.getValue().key());
        assertEquals("verse", deleteCaptor.getValue().bucket());
    }

    private byte[] createPng(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(new Color(22, 119, 255));
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }
}
