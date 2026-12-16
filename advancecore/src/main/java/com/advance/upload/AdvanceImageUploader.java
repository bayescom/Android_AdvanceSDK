package com.advance.upload;

import androidx.annotation.Keep;

import android.content.Context;

import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.itf.BYBaseCallBack;
import com.bayes.sdk.basic.util.BYLog;
import com.bayes.sdk.basic.util.BYCatch;
import com.bayes.sdk.basic.util.BYStringUtil;
import com.bayes.sdk.basic.util.BYThreadUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 图片上传能力（聚合 SDK / 素材巡检用）。
 * <p>
 * 独立于基础库 {@code BYNetRequest}：后者固定 JSON body + gzip，无法承载 multipart。
 * 也不放在基础库：截屏、采样、素材关联属于聚合业务，基础库只保留通用网络能力。
 * <p>
 * 行为约定：
 * <ul>
 *   <li>字段名默认 images，多张重复同名 part；本地校验 ≤9 张 / 单张 ≤5MB / 总 ≤20MB /
 *       jpg+jpeg+png+gif+webp+bmp</li>
 *   <li>长度预计算 + 固定长度流式写，不 gzip、不 chunked、不整包读入内存</li>
 *   <li>不自动重试；失败项通过 {@link AdvanceImageUploadResult#failed} 与
 *       {@link AdvanceImageUploadResult#getRetryableItems(List)} 交给调用方决定</li>
 *   <li>HTTP 200 且响应可解析即 onSuccess（含 PARTIAL_SUCCESS / ALL_FAILED）；
 *       传输失败、参数非法、解析失败走 onFailed</li>
 *   <li>只负责传输，不截屏、不压缩、不落盘、不重试</li>
 * </ul>
 */
@Keep
public final class AdvanceImageUploader {

    private static final String TAG = "[AdvanceImageUploader] ";
    private static final int CORE_SIZE = 2;
    private static final int MAX_QUEUE = 4;
    private static final ThreadPoolExecutor UPLOAD_POOL;

    static {
        ThreadPoolExecutor pool = null;
        try {
            pool = new ThreadPoolExecutor(CORE_SIZE, CORE_SIZE, 30L, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<Runnable>(MAX_QUEUE),
                    new ThreadFactory() {
                        private final AtomicInteger seq = new AtomicInteger(1);

                        @Override
                        public Thread newThread(Runnable runnable) {
                            Thread thread = new Thread(runnable,
                                    "advance-image-upload-" + seq.getAndIncrement());
                            thread.setDaemon(true);
                            return thread;
                        }
                    },
                    new ThreadPoolExecutor.AbortPolicy());
            pool.allowCoreThreadTimeOut(true);
        } catch (Throwable e) {
            BYCatch.onCaught(e, true, BYCatch.LEVEL_ERROR);
        }
        UPLOAD_POOL = pool;
    }

    private AdvanceImageUploader() {
    }

    /**
     * @param context 仅 Uri 来源需要；File / byte[] 可传 null
     */
    public static void upload(Context context, List<AdvanceImageUploadItem> items,
                              AdvanceImageUploadCallBack callback) {
        upload(context, items, null, callback);
    }

    public static void upload(final Context context,
                              final List<AdvanceImageUploadItem> items,
                              AdvanceImageUploadConfig config,
                              final AdvanceImageUploadCallBack callback) {
        final AdvanceImageUploadConfig cfg = config == null ? new AdvanceImageUploadConfig() : config;
        final long startMs = System.currentTimeMillis();

        if (items == null || items.isEmpty()) {
            dispatchFailure(cfg, callback, AdvanceImageUploadConfig.ERR_INVALID_PARAM, "未选择图片", startMs);
            return;
        }
        if (items.size() > AdvanceImageUploadConfig.MAX_IMAGE_COUNT) {
            dispatchFailure(cfg, callback, AdvanceImageUploadConfig.ERR_INVALID_PARAM,
                    "单次最多 " + AdvanceImageUploadConfig.MAX_IMAGE_COUNT + " 张，当前 "
                            + items.size() + " 张", startMs);
            return;
        }

        Runnable task = new Runnable() {
            @Override
            public void run() {
                AdvanceImageUploadResult result;
                try {
                    result = doUpload(context, items, cfg, startMs);
                } catch (Throwable e) {
                    BYCatch.onCaught(e, true, BYCatch.LEVEL_ERROR);
                    result = new AdvanceImageUploadResult();
                    result.code = AdvanceImageUploadConfig.ERR_CODE_EXCEPTION;
                    result.transportError = "上传执行异常：" + e.getClass().getSimpleName();
                    result.costMs = System.currentTimeMillis() - startMs;
                }
                dispatchResult(cfg, callback, result);
            }
        };

        if (UPLOAD_POOL == null) {
            new Thread(task, "advance-image-upload-fallback").start();
            return;
        }
        try {
            UPLOAD_POOL.execute(task);
        } catch (RejectedExecutionException e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            dispatchFailure(cfg, callback, AdvanceImageUploadConfig.ERR_TASK_REJECTED,
                    "上传队列已满，请稍后重试", startMs);
        } catch (Throwable e) {
            BYCatch.onCaught(e, true, BYCatch.LEVEL_ERROR);
            dispatchFailure(cfg, callback, AdvanceImageUploadConfig.ERR_TASK_REJECTED,
                    "上传任务提交失败", startMs);
        }
    }

    private static AdvanceImageUploadResult doUpload(Context context,
                                                     List<AdvanceImageUploadItem> items,
                                                     AdvanceImageUploadConfig cfg,
                                                     long startMs) {
        AdvanceImageUploadResult result = new AdvanceImageUploadResult();

        long[] sizes = new long[items.size()];
        String invalid = checkItems(items, context, sizes, result.requestFileNames);
        if (invalid != null) {
            result.clientRejected = true;
            result.code = AdvanceImageUploadConfig.ERR_INVALID_PARAM;
            result.clientMessage = invalid;
            result.costMs = System.currentTimeMillis() - startMs;
            return result;
        }

        HttpURLConnection connection = null;
        try {
            AdvanceMultipartBody body = new AdvanceMultipartBody(context);
            for (int i = 0; i < items.size(); i++) {
                AdvanceImageUploadItem item = items.get(i);
                String mime = resolveMime(item);
                String fileName = resolveFileName(item, i, mime);
                body.addPart(cfg.fieldName, fileName, mime, item, sizes[i]);
            }

            long totalLength = body.contentLength();
            if (totalLength <= 0 || totalLength > Integer.MAX_VALUE) {
                result.clientRejected = true;
                result.code = AdvanceImageUploadConfig.ERR_INVALID_PARAM;
                result.clientMessage = "请求体长度非法：" + totalLength;
                result.costMs = System.currentTimeMillis() - startMs;
                return result;
            }

            connection = (HttpURLConnection) new URL(resolveUrl(cfg.uploadUrl)).openConnection();
            connection.setConnectTimeout(cfg.connectTimeoutMs);
            connection.setReadTimeout(cfg.readTimeoutMs);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setDoInput(true);
            connection.setUseCaches(false);
            connection.setRequestProperty("Content-Type",
                    "multipart/form-data; boundary=" + body.boundary());
            connection.setRequestProperty("Charset", "UTF-8");
            connection.setFixedLengthStreamingMode((int) totalLength);
            connection.connect();

            OutputStream out = connection.getOutputStream();
            try {
                body.writeTo(out);
            } finally {
                closeQuietly(out);
            }

            result.httpCode = connection.getResponseCode();
            InputStream responseStream = result.httpCode >= 400
                    ? connection.getErrorStream() : connection.getInputStream();
            result.rawBody = readAll(responseStream);
            BYLog.d(TAG + "http=" + result.httpCode + ", parts=" + body.partCount()
                    + ", bytes=" + totalLength
                    + ", cost=" + (System.currentTimeMillis() - startMs) + "ms");

            if (result.httpCode != HttpURLConnection.HTTP_OK) {
                result.code = AdvanceImageUploadConfig.ERR_NET_FAILED;
                result.transportError = "HTTP " + result.httpCode
                        + ", body=" + preview(result.rawBody);
                return result;
            }
            parseBody(result);
        } catch (SocketTimeoutException e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            result.code = AdvanceImageUploadConfig.ERR_NET_TIME_OUT;
            result.transportError = "请求超时（connect " + cfg.connectTimeoutMs
                    + "ms / read " + cfg.readTimeoutMs + "ms）";
        } catch (Throwable e) {
            BYCatch.onCaught(e, true, BYCatch.LEVEL_ERROR);
            result.code = AdvanceImageUploadConfig.ERR_CODE_EXCEPTION;
            result.transportError = "上传失败：" + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : (" " + e.getMessage()));
        } finally {
            if (connection != null) {
                try {
                    connection.disconnect();
                } catch (Throwable e) {
                    BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                }
            }
            result.costMs = System.currentTimeMillis() - startMs;
        }
        return result;
    }

    /**
     * 本地校验并顺便把每张的长度、最终文件名算出来（避免二次 IO）。
     *
     * @return null 表示通过，否则为拒绝原因
     */
    private static String checkItems(List<AdvanceImageUploadItem> items, Context context,
                                     long[] sizes, List<String> names) {
        long total = 0;
        for (int i = 0; i < items.size(); i++) {
            AdvanceImageUploadItem item = items.get(i);
            if (item == null) {
                return "第 " + (i + 1) + " 项为空";
            }
            if (!item.hasSource()) {
                return "第 " + (i + 1) + " 项缺少图片来源";
            }
            String mime = resolveMime(item);
            if (mime == null) {
                return "第 " + (i + 1) + " 项格式不受支持，仅支持 jpg/jpeg/png/gif/webp/bmp";
            }
            long size = item.length(context);
            if (size <= 0) {
                return "第 " + (i + 1) + " 项不可读或无法获取文件大小";
            }
            if (size > AdvanceImageUploadConfig.MAX_SINGLE_BYTES) {
                return "第 " + (i + 1) + " 项超过单张 5MB（" + formatSize(size) + "）";
            }
            sizes[i] = size;
            names.add(resolveFileName(item, i, mime));
            total += size;
        }
        long estimated = total + items.size() * 4096L;
        if (estimated > AdvanceImageUploadConfig.MAX_TOTAL_BYTES) {
            return "总大小超过 20MB（约 " + formatSize(estimated) + "）";
        }
        return null;
    }

    private static void parseBody(AdvanceImageUploadResult result) {
        if (BYStringUtil.isEmpty(result.rawBody)) {
            result.parseFailed = true;
            result.code = AdvanceImageUploadConfig.ERR_PARSE_FAILED;
            result.transportError = "响应为空";
            return;
        }
        try {
            LogUtil.devDebug(TAG + "result.rawBody = " + result.rawBody);
            JSONObject object = new JSONObject(result.rawBody);
            result.code = object.optInt("code", -1);
            result.msg = object.optString("msg", "");
            result.total = object.optInt("total", result.requestFileNames.size());
            result.successCount = object.optInt("success_count", 0);
            result.failCount = object.optInt("fail_count", 0);

            JSONArray urls = object.optJSONArray("urls");
            if (urls != null) {
                for (int i = 0; i < urls.length(); i++) {
                    result.urls.add(urls.optString(i, ""));
                }
            }
            JSONArray failed = object.optJSONArray("failed");
            if (failed != null) {
                for (int i = 0; i < failed.length(); i++) {
                    JSONObject node = failed.optJSONObject(i);
                    if (node == null) {
                        continue;
                    }
                    AdvanceImageUploadFailed item = new AdvanceImageUploadFailed();
                    item.index = node.optInt("index", -1);
                    item.fileName = node.optString("filename", "");
                    item.error = node.optString("error", "");
                    result.failed.add(item);
                }
            }
            buildItemResults(result);
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            result.parseFailed = true;
            result.code = AdvanceImageUploadConfig.ERR_PARSE_FAILED;
            result.transportError = "响应不是合法 JSON：" + preview(result.rawBody);
        }
    }

    /**
     * 把「仅成功项的 urls」还原到请求下标上。
     * urls 数量与「总数 - 失败数」不一致时不猜、不硬映射。
     */
    private static void buildItemResults(AdvanceImageUploadResult result) {
        int total = result.total;
        if (total <= 0) {
            total = result.urls.size() + result.failCount;
        }
        if (total <= 0) {
            return;
        }
        boolean[] bad = new boolean[total];
        String[] errors = new String[total];
        for (int i = 0; i < result.failed.size(); i++) {
            AdvanceImageUploadFailed failed = result.failed.get(i);
            if (failed.index >= 0 && failed.index < total) {
                bad[failed.index] = true;
                errors[failed.index] = failed.error;
            }
        }
        int okSlots = total - result.failCount;
        if (okSlots < 0 || result.urls.size() != okSlots) {
            result.mappingSkipped = true;
            return;
        }
        int urlIndex = 0;
        for (int i = 0; i < total; i++) {
            AdvanceImageUploadResult.ItemResult item = new AdvanceImageUploadResult.ItemResult();
            item.index = i;
            if (i < result.requestFileNames.size()) {
                item.fileName = result.requestFileNames.get(i);
            }
            if (bad[i]) {
                item.success = false;
                item.error = errors[i];
            } else {
                item.success = true;
                item.url = result.urls.get(urlIndex++);
            }
            result.itemResults.add(item);
        }
    }

    private static void dispatchResult(final AdvanceImageUploadConfig cfg,
                                       final AdvanceImageUploadCallBack callback,
                                       final AdvanceImageUploadResult result) {
        if (callback == null) {
            return;
        }
        final boolean success = !result.clientRejected
                && result.transportError == null
                && !result.parseFailed;
        final int failCode;
        final String failReason;
        if (success) {
            failCode = 0;
            failReason = null;
        } else if (result.clientRejected) {
            failCode = result.code;
            failReason = result.clientMessage;
        } else {
            failCode = result.code > 0 ? result.code : AdvanceImageUploadConfig.ERR_NET_FAILED;
            failReason = result.transportError;
        }

        final Runnable action = new Runnable() {
            @Override
            public void run() {
                try {
                    if (success) {
                        callback.onSuccess(result);
                    } else {
                        callback.onFailed(failCode, failReason);
                    }
                } catch (Throwable e) {
                    BYCatch.onCaught(e, true, BYCatch.LEVEL_ERROR);
                }
            }
        };

        if (cfg.callbackOnMainThread) {
            BYThreadUtil.switchMainThread(new BYBaseCallBack() {
                @Override
                public void call() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private static void dispatchFailure(AdvanceImageUploadConfig cfg, AdvanceImageUploadCallBack callback,
                                        int code, String reason, long startMs) {
        AdvanceImageUploadResult result = new AdvanceImageUploadResult();
        result.clientRejected = true;
        result.code = code;
        result.clientMessage = reason;
        result.costMs = System.currentTimeMillis() - startMs;
        dispatchResult(cfg, callback, result);
    }

    private static String resolveUrl(String url) {
        if (BYStringUtil.isEmpty(url)) {
            return AdvanceImageUploadConfig.DEFAULT_UPLOAD_URL;
        }
        return url.trim();
    }

    /**
     * 显式 MIME 优先，其次按文件名扩展名推断；都不合法返回 null
     */
    private static String resolveMime(AdvanceImageUploadItem item) {
        if (item == null) {
            return null;
        }
        String explicit = normalizeMime(item.mimeType);
        if (explicit != null) {
            return explicit;
        }
        return mimeOfExt(extOfName(item.fileName));
    }

    private static String normalizeMime(String mime) {
        if (BYStringUtil.isEmpty(mime)) {
            return null;
        }
        String value = mime.trim().toLowerCase(Locale.US);
        if ("image/jpg".equals(value)) {
            value = "image/jpeg";
        } else if ("image/x-ms-bmp".equals(value)) {
            value = "image/bmp";
        }
        if ("image/jpeg".equals(value) || "image/png".equals(value)
                || "image/gif".equals(value) || "image/webp".equals(value)
                || "image/bmp".equals(value)) {
            return value;
        }
        return null;
    }

    private static String extOfName(String name) {
        if (BYStringUtil.isEmpty(name)) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot >= name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.US);
    }

    private static String mimeOfExt(String ext) {
        if ("jpg".equals(ext) || "jpeg".equals(ext)) {
            return "image/jpeg";
        }
        if ("png".equals(ext)) {
            return "image/png";
        }
        if ("gif".equals(ext)) {
            return "image/gif";
        }
        if ("webp".equals(ext)) {
            return "image/webp";
        }
        if ("bmp".equals(ext)) {
            return "image/bmp";
        }
        return null;
    }

    private static String extOfMime(String mime) {
        if ("image/jpeg".equals(mime)) {
            return "jpg";
        }
        if ("image/png".equals(mime)) {
            return "png";
        }
        if ("image/gif".equals(mime)) {
            return "gif";
        }
        if ("image/webp".equals(mime)) {
            return "webp";
        }
        if ("image/bmp".equals(mime)) {
            return "bmp";
        }
        return "jpg";
    }

    /**
     * 生成服务端安全的文件名：只保留字母数字与 _-，去掉引号、换行、路径分隔符，
     * 长度截断后强制拼上真实扩展名（接口要求 filename 必带扩展名）。
     */
    private static String resolveFileName(AdvanceImageUploadItem item, int index, String mime) {
        String ext = extOfMime(mime);
        String base = "";
        if (item != null && !BYStringUtil.isEmpty(item.fileName)) {
            String raw = item.fileName;
            int dot = raw.lastIndexOf('.');
            base = dot > 0 ? raw.substring(0, dot) : raw;
        }
        base = sanitizeFileName(base);
        if (base.length() == 0) {
            base = "img_" + index;
        }
        if (base.length() > 48) {
            base = base.substring(0, 48);
        }
        return base + "." + ext;
    }

    private static String sanitizeFileName(String raw) {
        if (BYStringUtil.isEmpty(raw)) {
            return "";
        }
        StringBuilder builder = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (safe) {
                builder.append(c);
            }
        }
        return builder.toString();
    }

    private static String readAll(InputStream input) {
        if (input == null) {
            return "";
        }
        ByteArrayOutputStream buffer = null;
        try {
            buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = input.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            return new String(buffer.toByteArray(), "UTF-8");
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return "";
        } finally {
            closeQuietly(input);
            closeQuietly(buffer);
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    private static String preview(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replace('\n', ' ').replace('\r', ' ').trim();
        if (text.length() > 300) {
            return text.substring(0, 300) + "...";
        }
        return text;
    }

    private static String formatSize(long size) {
        if (size >= 1024 * 1024) {
            return String.format(Locale.US, "%.1fMB", size / (1024.0 * 1024.0));
        }
        if (size >= 1024) {
            return String.format(Locale.US, "%.1fKB", size / 1024.0);
        }
        return size + "B";
    }
}
