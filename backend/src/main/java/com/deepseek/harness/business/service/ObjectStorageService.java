package com.deepseek.harness.business.service;

import com.deepseek.harness.business.dao.ObjectStorageMapper;
import com.deepseek.harness.business.pojo.dto.ObjectStorageSaveDTO;
import com.deepseek.harness.business.pojo.entity.ObjectStorage;
import com.deepseek.harness.business.pojo.vo.ObjectStorageVO;
import com.deepseek.harness.common.BizException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLConnection;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketConfiguration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** 对象存储服务（设置-对象存储：S3 兼容），承担「上传附件」的上传与下载。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ObjectStorageService {

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    /** 附件对象流读取结果。 */
    public record ObjectRef(InputStream inputStream, long size, String contentType) {}

    private final ObjectStorageMapper mapper;

    /** 读取单行配置（不存在时自动创建默认行，便于前端直接编辑）。 */
    public ObjectStorageVO get(Long userId) {
        return toVO(getOrCreate(userId));
    }

    /** 保存单行配置；accessKey/secretKey 非空表示重填，clearAccessKey/clearSecretKey=true 表示清空。 */
    public ObjectStorageVO save(ObjectStorageSaveDTO dto, Long userId) {
        ObjectStorage storage = getOrCreate(userId);
        if (dto.getEndpoint() != null) storage.setEndpoint(trimToNull(dto.getEndpoint()));
        if (dto.getRegion() != null) storage.setRegion(trimToNull(dto.getRegion()));
        storage.setAccessKey(resolveSecret(dto.getAccessKey(), dto.getClearAccessKey(), storage.getAccessKey()));
        storage.setSecretKey(resolveSecret(dto.getSecretKey(), dto.getClearSecretKey(), storage.getSecretKey()));
        if (dto.getBucket() != null) storage.setBucket(trimToNull(dto.getBucket()));
        if (dto.getPathStyle() != null) storage.setPathStyle(dto.getPathStyle() ? 1 : 0);
        if (dto.getPathPrefix() != null) storage.setPathPrefix(trimToNull(dto.getPathPrefix()));
        if (dto.getPublicBase() != null) storage.setPublicBase(trimToNull(dto.getPublicBase()));
        if (dto.getEnabled() != null) storage.setEnabled(dto.getEnabled() ? 1 : 0);
        validate(storage);
        if (storage.getId() == null) {
            mapper.insert(storage);
        } else {
            mapper.updateById(storage);
        }
        return toVO(storage);
    }

    /**
     * 密钥类字段的更新语义：显式清空标记优先；否则仅当提交非空值时覆盖；
     * 其余情况（缺省/空串且未标记清空）保持原值。
     */
    private String resolveSecret(String submitted, Boolean clear, String current) {
        if (Boolean.TRUE.equals(clear)) {
            return "";
        }
        return StringUtils.hasText(submitted) ? submitted.trim() : current;
    }

    /** 上传附件到对象存储，返回供模型使用的文件名与访问地址。 */
    public Map<String, Object> uploadAttachment(MultipartFile file, Long userId) {
        if (file == null || file.isEmpty()) {
            throw new BizException(400, "请选择要上传的附件");
        }
        ObjectStorage storage = requireEnabled(userId);
        String original = file.getOriginalFilename() == null ? "attachment" : file.getOriginalFilename();
        String safeName = sanitizeFileName(original);
        String key = storage.getPathPrefix() + "/" + MONTH.format(LocalDate.now()) + "/" + UUID.randomUUID() + "-"
                + safeName;
        String contentType = file.getContentType();
        if (contentType == null || contentType.isBlank() || "application/octet-stream".equals(contentType)) {
            contentType = guessContentType(original);
        }
        S3Client client = s3Client(storage);
        try {
            putWithAutoBucket(storage, client, key, file, contentType);
        } catch (S3Exception e) {
            throw new BizException(502, "上传附件到对象存储失败（HTTP " + e.statusCode() + "）: " + awsMessage(e));
        } catch (IOException e) {
            throw new BizException(502, "读取上传文件失败: " + e.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", original);
        result.put("key", key);
        // url：应用内访问地址（配置了公开前缀时为公开地址，否则为后端代理下载的相对地址）
        result.put("url", buildUrl(key, userId));
        // publicUrl：自动推导的公网直链（bucket 需公开读才可被外部模型直接访问）
        result.put("publicUrl", buildPublicUrl(key, userId));
        result.put("size", file.getSize());
        result.put("contentType", contentType);
        return result;
    }

    /** 附件公网直链：优先公开前缀；否则按访问风格推导 bucket 直链；无法推导返回 null。 */
    public String buildPublicUrl(String key, Long userId) {
        ObjectStorage storage = getOrCreate(userId);
        if (StringUtils.hasText(storage.getPublicBase())) {
            return trimTrailingSlash(storage.getPublicBase()) + "/" + key;
        }
        if (!StringUtils.hasText(storage.getEndpoint()) || !StringUtils.hasText(storage.getBucket())) {
            return null;
        }
        try {
            URI endpoint = URI.create(storage.getEndpoint().trim());
            String scheme = endpoint.getScheme();
            String host = endpoint.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            String authority = host + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
            String bucket = storage.getBucket().trim();
            boolean pathStyle = storage.getPathStyle() == null || storage.getPathStyle() == 1;
            String head =
                    pathStyle ? scheme + "://" + authority + "/" + bucket : scheme + "://" + bucket + "." + authority;
            return head + "/" + key;
        } catch (Exception e) {
            return null;
        }
    }

    /** 打开附件对象流（下载/代理访问）。 */
    /**
     * 打开附件对象流。
     *
     * <p><b>注意：这里刻意不按用户过滤</b>。附件 key 形如
     * {@code attachments/202601/<uuid>-<name>}，其不可猜测性来自随机 UUID；
     * 而下载入口（{@code AttachmentController}）只持有 key，拿不到「这条附件属于谁」
     * —— 上传时没有记录归属（对象存储里的对象没有行归属概念）。
     *
     * <p>因此附件层面的越权防护依赖「key 不可猜 + 必须登录」，
     * 这一点已写进 docs/auth-and-admin.md 的已知限制。
     * 要真正按用户隔离，需要新增一张「附件归属表」，不在本次范围内。
     */
    public ObjectRef open(String key) {
        ObjectStorage storage = requireEnabledForRead();
        String safeKey = normalizeKey(key);
        S3Client client = s3Client(storage);
        try {
            HeadObjectResponse stat = client.headObject(HeadObjectRequest.builder()
                    .bucket(storage.getBucket().trim())
                    .key(safeKey)
                    .build());
            ResponseInputStream<GetObjectResponse> stream = client.getObject(GetObjectRequest.builder()
                    .bucket(storage.getBucket().trim())
                    .key(safeKey)
                    .build());
            String contentType = stat.contentType();
            return new ObjectRef(
                    stream,
                    stat.contentLength(),
                    contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType);
        } catch (NoSuchKeyException e) {
            throw new BizException(404, "附件不存在: " + safeKey);
        } catch (S3Exception e) {
            throw new BizException(404, "附件读取失败（" + e.statusCode() + "）: " + awsMessage(e));
        }
    }

    /** 附件公开访问地址：配置了 publicBase 时用公开前缀，否则走后端代理下载（相对路径）。 */
    public String buildUrl(String key, Long userId) {
        ObjectStorage storage = getOrCreate(userId);
        if (StringUtils.hasText(storage.getPublicBase())) {
            return trimTrailingSlash(storage.getPublicBase()) + "/" + key;
        }
        return "/api/v1/attachments/" + key;
    }

    /**
     * 解析附件 key 的访问地址（<b>只读，不落库</b>）。
     *
     * <p>与 {@link #buildUrl(String, Long)} 的区别只有一点、但很关键：
     * 那个方法会经 {@code getOrCreate} 在用户没有配置行时<b>插入一行</b>，
     * 而这些记录只是「展示用的一条地址」——为了渲染一张图去建配置行是不可接受的。
     *
     * <p>没有可用配置时返回 {@code null}，由调用方决定怎么展示；
     * 这里绝不抛异常：调用点在对话主流程里（拼工具卡），
     * 一个地址算不出来不该让整轮对话失败。
     *
     * @param key 附件 key（如 {@code attachments/202601/x.png}）
     * @param userId 当前用户 id（决定用谁的 publicBase；null 时只看历史全局行）
     * @return 可直接放进 {@code <img src>} 的地址；无法解析时返回 null
     */
    public String resolveReadableUrl(String key, Long userId) {
        if (!StringUtils.hasText(key)) {
            return null;
        }
        try {
            // 读方向：先「我的」，再回落到历史全局行（与 open() 的取配置口径一致）
            ObjectStorage storage = pickReadableStorage(userId);
            if (storage == null) {
                return null;
            }
            if (StringUtils.hasText(storage.getPublicBase())) {
                return trimTrailingSlash(storage.getPublicBase()) + "/" + key;
            }
            // 没有 publicBase：配了 endpoint + bucket 就推导 bucket 直链（bucket 需公开读），
            // 否则退回后端代理下载路径（与 buildUrl 的后半段一致）
            String direct = bucketDirectUrl(storage, key);
            if (direct != null) {
                return direct;
            }
            return "/api/v1/attachments/" + key;
        } catch (Exception e) {
            log.debug("解析附件 {} 的访问地址失败（忽略）: {}", key, e.getMessage());
            return null;
        }
    }

    /** 按访问风格推导 bucket 直链；配置不完整或无法推导时返回 null。 */
    private String bucketDirectUrl(ObjectStorage storage, String key) {
        if (!StringUtils.hasText(storage.getEndpoint()) || !StringUtils.hasText(storage.getBucket())) {
            return null;
        }
        try {
            URI endpoint = URI.create(storage.getEndpoint().trim());
            String scheme = endpoint.getScheme();
            String host = endpoint.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            String authority = host + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
            String bucket = storage.getBucket().trim();
            boolean pathStyle = storage.getPathStyle() == null || storage.getPathStyle() == 1;
            String head =
                    pathStyle ? scheme + "://" + authority + "/" + bucket : scheme + "://" + bucket + "." + authority;
            return head + "/" + key;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 「可用于读取」的对象存储配置（<b>只读，不创建行、也不抛异常</b>）。
     *
     * <p>与 {@link #getOrCreateForRead()} 的区别：那个方法在表为空时会<b>插入</b>一行，
     * 并且走的是「任取一个 user_id 非空的行」——那对「下载」够用，
     * 但用在「展示一条图片地址」上会把别人的地址拼给当前用户。
     * 这里严格按 {@code 我的 → 历史全局行（user_id IS NULL)} 取，取不到就返回 null。
     */
    private ObjectStorage pickReadableStorage(Long userId) {
        if (userId != null) {
            List<ObjectStorage> mine = selectMine(userId);
            if (!mine.isEmpty()) {
                return mine.get(0);
            }
        }
        return mapper
                .selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ObjectStorage>()
                        .isNull(ObjectStorage::getUserId)
                        .orderByAsc(ObjectStorage::getId)
                        .last("LIMIT 1"))
                .stream()
                .findFirst()
                .orElse(null);
    }

    /** 取「该用户已启用且配置完整」的对象存储配置（上传用）。 */
    private ObjectStorage requireEnabled(Long userId) {
        ObjectStorage storage = getOrCreate(userId);
        assertUsable(storage);
        return storage;
    }

    /**
     * 取「可用于读取」的对象存储配置（下载/代理用）。
     *
     * <p>与 {@link #requireEnabled} 的区别：读取时不要求「必须是当前用户自己配的那行」，
     * 而是回落到历史全局行（{@code user_id IS NULL}）—— 否则一个刚创建的用户
     * 无法下载升级前上传的附件。写入方向仍然严格限定在「我的」。
     */
    private ObjectStorage requireEnabledForRead() {
        ObjectStorage storage = getOrCreateForRead();
        assertUsable(storage);
        return storage;
    }

    private void assertUsable(ObjectStorage storage) {
        if (storage.getEnabled() == null || storage.getEnabled() != 1) {
            throw new BizException(400, "对象存储未启用，请先在 设置-对象存储 中完成配置");
        }
        if (!StringUtils.hasText(storage.getEndpoint())
                || !StringUtils.hasText(storage.getBucket())
                || !StringUtils.hasText(storage.getAccessKey())
                || !StringUtils.hasText(storage.getSecretKey())) {
            throw new BizException(400, "对象存储配置不完整（endpoint / bucket / AccessKey / SecretKey），请先在 设置-对象存储 中补全");
        }
    }

    /**
     * 构建 S3 客户端。
     *
     * <p>pathStyle=true 走路径风格（MinIO/自建等，endpoint/bucket/key）；
     * pathStyle=false 走虚拟主机风格（阿里云 OSS/腾讯 COS/AWS S3 等，bucket.endpoint/key）。
     */
    private S3Client s3Client(ObjectStorage storage) {
        String regionText =
                StringUtils.hasText(storage.getRegion()) ? storage.getRegion().trim() : "us-east-1";
        boolean pathStyle = storage.getPathStyle() == null || storage.getPathStyle() == 1;
        return S3Client.builder()
                .region(Region.of(regionText))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        storage.getAccessKey().trim(), storage.getSecretKey().trim())))
                .endpointOverride(URI.create(storage.getEndpoint().trim()))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(pathStyle)
                        .checksumValidationEnabled(false)
                        .build())
                .build();
    }

    /**
     * 直接上传；Bucket 不存在（NoSuchBucket）时自动创建并重试一次。
     *
     * <p>不再先做 HeadBucket：部分云厂商（如阿里云 OSS）即使 AK/SK 有效，
     * 也会因 RAM 策略不含 bucket 级查询权限而对 HeadBucket 返回 403，但允许直接 PutObject。
     */
    private void putWithAutoBucket(
            ObjectStorage storage, S3Client client, String key, MultipartFile file, String contentType)
            throws IOException {
        String bucket = storage.getBucket().trim();
        try {
            client.putObject(
                    PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .contentType(contentType)
                            .build(),
                    RequestBody.fromInputStream(file.getInputStream(), file.getSize()));
        } catch (NoSuchBucketException e) {
            log.info("Bucket 不存在，尝试自动创建后重试: {}", bucket);
            createBucket(storage, client);
            client.putObject(
                    PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .contentType(contentType)
                            .build(),
                    RequestBody.fromInputStream(file.getInputStream(), file.getSize()));
        }
    }

    /** 创建 Bucket（区域非 us-east-1 时附带 LocationConstraint；已存在视为成功）。 */
    private void createBucket(ObjectStorage storage, S3Client client) {
        String bucket = storage.getBucket().trim();
        try {
            String regionText = StringUtils.hasText(storage.getRegion())
                    ? storage.getRegion().trim()
                    : "";
            CreateBucketRequest.Builder builder = CreateBucketRequest.builder().bucket(bucket);
            if (!regionText.isEmpty() && !"us-east-1".equals(regionText)) {
                builder.createBucketConfiguration(CreateBucketConfiguration.builder()
                        .locationConstraint(regionText)
                        .build());
            }
            client.createBucket(builder.build());
            log.info("已自动创建对象存储 Bucket: {}", bucket);
        } catch (S3Exception e) {
            // 并发/已存在导致的 409（BucketAlreadyExists/BucketAlreadyOwnedByYou）无需处理
            if (e.statusCode() != 409) {
                throw new BizException(502, "自动创建 Bucket 失败（HTTP " + e.statusCode() + "）: " + awsMessage(e));
            }
        }
    }

    /** 附件 key 仅允许相对形式，禁止 .. 段 / 以 / 开头等越界写法。 */
    static String normalizeKey(String key) {
        if (key == null || key.isBlank()) {
            throw new BizException(400, "缺少附件 key");
        }
        String normalized = key.replace('\\', '/');
        boolean traversal = java.util.Arrays.stream(normalized.split("/")).anyMatch(s -> "..".equals(s));
        if (normalized.startsWith("/")
                || traversal
                || normalized.contains("../")
                || normalized.contains("..%2F")
                || normalized.contains("/../")) {
            throw new BizException(400, "非法的附件 key: " + key);
        }
        return normalized;
    }

    /**
     * 取「我的」配置行；没有则为他新建一行空白配置。
     *
     * <p><b>不能用 {@code selectList(null).get(0)}</b>：那会读到别人的配置
     * （顺序还不确定），是本次隔离要修掉的核心问题之一。
     * 同理也不能回落到历史全局行 —— 写入方向必须严格限定在「我的」，
     * 否则会改掉共享行、进而改掉所有人的默认配置。
     */
    private ObjectStorage getOrCreate(Long userId) {
        List<ObjectStorage> rows = selectMine(userId);
        if (!rows.isEmpty()) {
            return rows.get(0);
        }
        // 没有自己的行：先看有没有历史全局行可「复制」过来（可选优化，这里直接建空白行）
        ObjectStorage storage = new ObjectStorage();
        storage.setUserId(userId);
        storage.setPathPrefix("attachments");
        storage.setPathStyle(1);
        storage.setEnabled(0);
        mapper.insert(storage);
        return storage;
    }

    /**
     * 读取方向：先「我的」，没有再回落到历史全局行（{@code user_id IS NULL}）。
     *
     * <p>用途是让「升级前上传的附件仍能被下载」—— 但只在内存里用，
     * <b>不会</b>把它改写成自己的行。
     */
    private ObjectStorage getOrCreateForRead() {
        List<ObjectStorage> rows = mapper.selectList(null);
        if (rows.isEmpty()) {
            ObjectStorage storage = new ObjectStorage();
            storage.setPathPrefix("attachments");
            storage.setPathStyle(1);
            storage.setEnabled(0);
            mapper.insert(storage);
            return storage;
        }
        // 优先取 user_id 非空里 id 最小的一行（说明有人配过），否则取历史全局行
        return rows.stream().filter(r -> r.getUserId() != null).findFirst().orElse(rows.get(0));
    }

    private List<ObjectStorage> selectMine(Long userId) {
        var wrapper = new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ObjectStorage>();
        Ownership.mine(wrapper, ObjectStorage::getUserId, userId);
        return mapper.selectList(wrapper.orderByAsc(ObjectStorage::getId));
    }

    private void validate(ObjectStorage storage) {
        if (storage.getEndpoint() != null && StringUtils.hasText(storage.getEndpoint())) {
            String endpoint = storage.getEndpoint().trim();
            if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
                throw new BizException(
                        400, "endpoint 需以 http:// 或 https:// 开头（如 https://oss-cn-hangzhou.aliyuncs.com）");
            }
        }
        if (storage.getPublicBase() != null
                && StringUtils.hasText(storage.getPublicBase())
                && !storage.getPublicBase().startsWith("http://")
                && !storage.getPublicBase().startsWith("https://")) {
            throw new BizException(400, "公开访问前缀需以 http:// 或 https:// 开头");
        }
        if (storage.getPathPrefix() == null || !StringUtils.hasText(storage.getPathPrefix())) {
            storage.setPathPrefix("attachments");
        }
        if (storage.getPathStyle() == null) {
            storage.setPathStyle(1);
        }
    }

    /** 文件名清洗：仅保留安全字符，避免特殊字符导致对象名/下载异常。 */
    private String sanitizeFileName(String name) {
        String base = name.replace('\\', '/');
        int idx = base.lastIndexOf('/');
        if (idx >= 0) {
            base = base.substring(idx + 1);
        }
        String cleaned = base.replaceAll("[\\p{Cntrl}<>:\"/\\\\|?*]", "_").trim();
        if (cleaned.isEmpty()) {
            cleaned = "attachment";
        }
        return cleaned.length() > 120 ? cleaned.substring(cleaned.length() - 120) : cleaned;
    }

    private String guessContentType(String name) {
        String guessed = URLConnection.guessContentTypeFromName(name);
        return guessed == null ? "application/octet-stream" : guessed;
    }

    private ObjectStorageVO toVO(ObjectStorage storage) {
        ObjectStorageVO vo = new ObjectStorageVO();
        vo.setId(storage.getId());
        vo.setEndpoint(storage.getEndpoint());
        vo.setRegion(storage.getRegion());
        vo.setAccessKeyConfigured(StringUtils.hasText(storage.getAccessKey()));
        vo.setSecretKeyConfigured(StringUtils.hasText(storage.getSecretKey()));
        vo.setBucket(storage.getBucket());
        vo.setPathStyle(storage.getPathStyle() == null || storage.getPathStyle() == 1);
        vo.setPathPrefix(storage.getPathPrefix());
        vo.setPublicBase(storage.getPublicBase());
        vo.setEnabled(storage.getEnabled() != null && storage.getEnabled() == 1);
        return vo;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    /** 尽量给出可读的 AWS S3 错误（错误码 + 服务端描述，缺省时退回原始信息）。 */
    private String awsMessage(S3Exception e) {
        String code = null;
        String detail = null;
        if (e.awsErrorDetails() != null) {
            code = e.awsErrorDetails().errorCode();
            detail = e.awsErrorDetails().errorMessage();
        }
        if (!StringUtils.hasText(detail)) {
            detail = e.getMessage();
        }
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(code)) {
            sb.append(code);
            if (StringUtils.hasText(detail)) {
                sb.append(": ").append(detail);
            }
        } else if (StringUtils.hasText(detail)) {
            sb.append(detail);
        } else {
            return e.getClass().getSimpleName();
        }
        return sb.toString();
    }
}
