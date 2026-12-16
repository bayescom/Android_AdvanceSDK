package com.advance.upload;

import androidx.annotation.Keep;

import android.content.Context;

import com.bayes.sdk.basic.util.BYLog;
import com.bayes.sdk.basic.util.BYCatch;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 最小 multipart/form-data 拼装器（聚合 SDK 内部使用，不引第三方网络库）。
 * <p>
 * 包内可见，不作为对外 API；对外只暴露 {@link AdvanceImageUploader}。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>先 {@link #contentLength()} 预计算总长，调用方用 setFixedLengthStreamingMode，
 *       既不走 chunked（部分网关不接受），也不把 20MB 全量读进内存</li>
 *   <li>每个 part 都写同名 field（接口要求多张重复 images）</li>
 *   <li>写入时校验实际字节数与预计算一致，防止文件在上传过程中被清理/改写导致 Content-Length 不符</li>
 * </ul>
 */
class AdvanceMultipartBody {

    private static final String TAG = "[AdvanceMultipartBody] ";
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final byte[] CRLF = new byte[]{0x0D, 0x0A};

    private final Context context;
    private final String boundary;
    private final List<Part> parts = new ArrayList<>();

    AdvanceMultipartBody(Context context) {
        this.context = context;
        this.boundary = "----BYUpload" + UUID.randomUUID().toString().replace("-", "");
    }

    String boundary() {
        return boundary;
    }

    int partCount() {
        return parts.size();
    }

    /**
     * 追加一个文件 part。
     *
     * @param size 该 part 的字节长度，必须与实际读取长度完全一致
     */
    void addPart(String fieldName, String fileName, String mimeType,
                 AdvanceImageUploadItem item, long size) {
        if (item == null || size < 0) {
            return;
        }
        parts.add(new Part(fieldName, fileName, mimeType, item, size));
    }

    /**
     * 整个请求体的字节长度（含 boundary、header、结尾）
     */
    long contentLength() {
        long length = 0;
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            length += headOf(part).length + part.size + CRLF.length;
        }
        return length + tail().length;
    }

    void writeTo(OutputStream out) throws IOException {
        if (out == null) {
            throw new IOException("output stream is null");
        }
        byte[] buffer = new byte[8192];
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            out.write(headOf(part));

            InputStream input = null;
            long written = 0;
            try {
                input = part.item.openStream(context);
                int read;
                while ((read = input.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    written += read;
                }
            } finally {
                closeQuietly(input);
            }

            if (written != part.size) {
                throw new IOException("image changed during upload: expected "
                        + part.size + " but " + written);
            }
            out.write(CRLF);
        }
        out.write(tail());
        out.flush();
    }

    private byte[] headOf(Part part) {
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + part.fieldName
                + "\"; filename=\"" + part.fileName + "\"\r\n"
                + "Content-Type: " + part.mimeType + "\r\n"
                + "\r\n";
        return head.getBytes(UTF_8);
    }

    private byte[] tail() {
        return ("--" + boundary + "--\r\n").getBytes(UTF_8);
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

    private static class Part {
        final String fieldName;
        final String fileName;
        final String mimeType;
        final AdvanceImageUploadItem item;
        final long size;

        Part(String fieldName, String fileName, String mimeType, AdvanceImageUploadItem item, long size) {
            this.fieldName = fieldName;
            this.fileName = fileName;
            this.mimeType = mimeType;
            this.item = item;
            this.size = size;
        }
    }
}
