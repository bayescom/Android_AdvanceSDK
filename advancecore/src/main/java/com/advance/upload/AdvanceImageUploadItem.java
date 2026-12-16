package com.advance.upload;

import androidx.annotation.Keep;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import com.bayes.sdk.basic.model.BYBaseModel;
import com.bayes.sdk.basic.util.BYLog;
import com.bayes.sdk.basic.util.BYCatch;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 单张待上传图片。
 * <p>
 * 三种来源任选一种：{@link #file} / {@link #bytes} / {@link #uri}。
 * 文件名与 MIME 可显式指定；都不指定时无法推断格式，会在校验阶段被拒绝。
 */
@Keep
public class AdvanceImageUploadItem extends BYBaseModel {

    private static final String TAG = "[AdvanceImageUploadItem] ";

    public File file;
    public byte[] bytes;
    public Uri uri;
    /**
     * 期望的上传文件名，可不带扩展名，最终会按真实格式补全并清洗
     */
    public String fileName;
    /**
     * 图片 MIME，如 image/png；为空时按 fileName 扩展名推断
     */
    public String mimeType;

    public static AdvanceImageUploadItem fromFile(File file) {
        return fromFile(file, null);
    }

    public static AdvanceImageUploadItem fromFile(File file, String fileName) {
        AdvanceImageUploadItem item = new AdvanceImageUploadItem();
        item.file = file;
        item.fileName = fileName;
        return item;
    }

    public static AdvanceImageUploadItem fromBytes(byte[] bytes, String fileName) {
        AdvanceImageUploadItem item = new AdvanceImageUploadItem();
        item.bytes = bytes;
        item.fileName = fileName;
        return item;
    }

    public static AdvanceImageUploadItem fromUri(Uri uri, String fileName) {
        AdvanceImageUploadItem item = new AdvanceImageUploadItem();
        item.uri = uri;
        item.fileName = fileName;
        return item;
    }

    public boolean hasSource() {
        return file != null || (bytes != null && bytes.length > 0) || uri != null;
    }

    /**
     * 返回字节长度。Uri 通过 ContentResolver 查询；查不到（-1）时由调用方判定为不可用，
     * 因为 multipart 需要预计算 Content-Length，不能边读边猜。
     */
    public long length(Context context) {
        try {
            if (bytes != null) {
                return bytes.length;
            }
            if (file != null) {
                return file.exists() ? file.length() : -1;
            }
            if (uri != null) {
                return queryUriSize(context, uri);
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
        return -1;
    }

    public InputStream openStream(Context context) throws IOException {
        if (bytes != null) {
            return new ByteArrayInputStream(bytes);
        }
        if (file != null) {
            return new FileInputStream(file);
        }
        if (uri != null) {
            if (context == null) {
                throw new IOException("context is null, uri source requires a Context");
            }
            InputStream input = context.getContentResolver().openInputStream(uri);
            if (input == null) {
                throw new IOException("openInputStream returned null");
            }
            return input;
        }
        throw new IOException("no image source");
    }

    private static long queryUriSize(Context context, Uri uri) {
        if (context == null) {
            return -1;
        }
        ContentResolver resolver = context.getContentResolver();
        AssetFileDescriptor descriptor = null;
        try {
            descriptor = resolver.openAssetFileDescriptor(uri, "r");
            if (descriptor != null) {
                long length = descriptor.getLength();
                if (length > 0) {
                    return length;
                }
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        } finally {
            if (descriptor != null) {
                try {
                    descriptor.close();
                } catch (Throwable e) {
                    BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                }
            }
        }

        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    long length = cursor.getLong(index);
                    if (length > 0) {
                        return length;
                    }
                }
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable e) {
                    BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                }
            }
        }
        return -1;
    }
}
