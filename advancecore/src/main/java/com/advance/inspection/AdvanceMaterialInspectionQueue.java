package com.advance.inspection;

import android.content.Context;

import androidx.annotation.Keep;

import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.util.BYCatch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 素材巡检磁盘队列（独立目录，不占广告缓存）。
 * <p>
 * 每条记录 = 一个同名 .json 元数据文件 +（截图路径）一个 .jpg 图片文件；写入用临时文件 + rename
 * 原子提交，崩溃后只恢复完整记录。自渲染素材链接路径只有 .json（meta 带 image_urls，无 .jpg），
 * 这类"纯链接记录"同样可上报。孤立临时文件在启动时清理。
 * <p>
 * 上限（客户端硬编码常量，Q6 不下发）：最多 100 条 / 20MB / 单条 500KB / 24h TTL /
 * 每日上传 50 张 10MB。任一触顶按"过期优先、其次最旧"淘汰，不阻塞广告业务。
 */
@Keep
public final class AdvanceMaterialInspectionQueue {

    private static final String TAG = "[AdvMaterialQueue] ";
    private static final String DIR = "advance_material_inspection";
    private static final int MAX_COUNT = 100;
    private static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final long TTL_MS = 24L * 60 * 60 * 1000;

    private final File dir;

    public AdvanceMaterialInspectionQueue(Context context) {
        File base = context != null ? context.getCacheDir() : null;
        this.dir = new File(base != null ? base : new File(System.getProperty("java.io.tmpdir")), DIR);
        try {
            if (!dir.exists()) {
                dir.mkdirs();
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
        cleanupOrphansAndExpired();
        LogUtil.devDebug(TAG + "init: dir=" + dir.getAbsolutePath()
                + ", pending=" + count() + ", orphans/expired cleaned");
    }

    /**
     * 一条待上报记录
     */
    public static final class Record {
        public String sampleId;
        public byte[] jpeg;
        public JSONObject meta;
        public File jpegFile;
        public File metaFile;
    }

    /**
     * 原子入队：先写 .tmp 再 rename。支持两类记录：
     * ① 截图路径：jpeg 非空 → 写 .jpg + .json；
     * ② 纯链接路径：jpeg 为 null 且 meta.image_urls 非空 → 只写 .json。
     * 其它情况（无图也无链接）拒绝。
     */
    public synchronized Record enqueue(String sampleId, byte[] jpeg, JSONObject meta) {
        if (sampleId == null) {
            return null;
        }
        boolean hasImage = jpeg != null && jpeg.length > 0;
        boolean hasLink = hasImageUrls(meta);
        if (!hasImage && !hasLink) {
            LogUtil.devDebug(TAG + "enqueue rejected: no image and no image_urls, sample=" + sampleId);
            return null;
        }
        try {
            enforceLimits(hasImage ? jpeg.length : 0);
            File jpg = hasImage ? new File(dir, sampleId + ".jpg") : null;
            File json = new File(dir, sampleId + ".json");
            if (hasImage) {
                writeAtomic(jpg, jpeg);
            }
            String metaStr = meta == null ? new JSONObject().toString() : meta.toString();
            writeAtomic(json, metaStr.getBytes("UTF-8"));
            Record r = new Record();
            r.sampleId = sampleId;
            r.jpeg = hasImage ? jpeg : null;
            r.meta = meta;
            r.jpegFile = jpg;
            r.metaFile = json;
            return r;
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return null;
        }
    }

    /**
     * meta 是否含非空 image_urls 数组。
     */
    private static boolean hasImageUrls(JSONObject meta) {
        try {
            if (meta == null) {
                return false;
            }
            JSONArray urls = meta.optJSONArray("image_urls");
            return urls != null && urls.length() > 0;
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return false;
        }
    }

    /**
     * 取所有完整待上报记录（按元数据文件创建时间升序）：
     * 以 .json 为准遍历，配对 .jpg 存在则带图，不存在但 meta 有 image_urls 则是纯链接记录。
     */
    public synchronized List<Record> pending() {
        List<Record> result = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null) {
            return result;
        }
        for (File f : files) {
            if (!f.getName().endsWith(".json")) {
                continue;
            }
            String base = f.getName().substring(0, f.getName().length() - 5);
            File jpg = new File(dir, base + ".jpg");
            try {
                JSONObject meta = new JSONObject(readAllAsString(f));
                Record r = new Record();
                r.sampleId = base;
                r.meta = meta;
                r.metaFile = f;
                if (jpg.exists()) {
                    r.jpeg = readAll(jpg);
                    r.jpegFile = jpg;
                } else if (!hasImageUrls(meta)) {
                    // 既无图又无链接：残缺记录，跳过
                    continue;
                }
                result.add(r);
            } catch (Throwable e) {
                BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            }
        }
        Collections.sort(result, new Comparator<Record>() {
            @Override
            public int compare(Record a, Record b) {
                long ta = a.metaFile.lastModified();
                long tb = b.metaFile.lastModified();
                return ta < tb ? -1 : (ta == tb ? 0 : 1);
            }
        });
        return result;
    }

    /**
     * 上报成功后删除一条记录。
     */
    public synchronized void remove(Record r) {
        if (r == null) {
            return;
        }
        deleteQuietly(r.jpegFile);
        deleteQuietly(r.metaFile);
    }

    /**
     * 当前待上报条数（诊断用）
     */
    public synchronized int count() {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int n = 0;
        for (File f : files) {
            if (f.getName().endsWith(".json")) {
                n++;
            }
        }
        return n;
    }

    private void enforceLimits(long incomingBytes) {
        List<Record> all = pending();
        long total = incomingBytes;
        for (Record r : all) {
            total += r.jpeg == null ? 0 : r.jpeg.length;
        }
        int removeCount = Math.max(0, all.size() + 1 - MAX_COUNT);
        int idx = 0;
        int evicted = 0;
        // 先淘汰过期，再淘汰最旧，直到条数与字节都达标
        while (idx < all.size()
                && (removeCount > 0 || total > MAX_BYTES)) {
            Record victim = all.get(idx);
            File timeRef = victim.metaFile != null ? victim.metaFile : victim.jpegFile;
            boolean expired = timeRef != null
                    && System.currentTimeMillis() - timeRef.lastModified() > TTL_MS;
            if (removeCount > 0 || expired || total > MAX_BYTES) {
                total -= victim.jpeg == null ? 0 : victim.jpeg.length;
                remove(victim);
                evicted++;
                if (removeCount > 0) {
                    removeCount--;
                }
            }
            idx++;
        }
        if (evicted > 0) {
            LogUtil.devDebug(TAG + "limit enforced: evicted=" + evicted
                    + ", count=" + all.size() + "/" + MAX_COUNT
                    + ", bytes=" + (total / 1024) + "KB/" + (MAX_BYTES / 1024) + "KB");
        }
    }

    private void cleanupOrphansAndExpired() {
        try {
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            for (File f : files) {
                String name = f.getName();
                if (name.endsWith(".tmp")) {
                    deleteQuietly(f);
                    continue;
                }
                if (System.currentTimeMillis() - f.lastModified() > TTL_MS) {
                    deleteQuietly(f);
                    continue;
                }
                if (name.endsWith(".json")) {
                    File jpg = new File(dir, name.substring(0, name.length() - 5) + ".jpg");
                    if (!jpg.exists()) {
                        // 无配对 .jpg 时，只有 meta 带 image_urls 的纯链接记录才保留（自渲染短路路径）
                        JSONObject meta = null;
                        try {
                            meta = new JSONObject(readAllAsString(f));
                        } catch (Throwable ignore) {
                            BYCatch.onCaught(ignore, false, BYCatch.LEVEL_WARN);
                        }
                        if (!hasImageUrls(meta)) {
                            deleteQuietly(f);
                        }
                    }
                }
            }
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    private static void writeAtomic(File target, byte[] data) throws IOException {
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp);
            fos.write(data);
            fos.flush();
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                    BYCatch.onCaught(ignored, false, BYCatch.LEVEL_WARN);
                }
            }
        }
        if (!tmp.renameTo(target)) {
            throw new IOException("rename failed: " + target.getName());
        }
    }

    private static byte[] readAll(File f) throws IOException {
        java.io.FileInputStream fis = null;
        try {
            fis = new java.io.FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {
                    BYCatch.onCaught(ignored, false, BYCatch.LEVEL_WARN);
                }
            }
        }
    }

    private static String readAllAsString(File f) throws IOException {
        return new String(readAll(f), "UTF-8");
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists() && !f.delete()) {
            LogUtil.devDebug(TAG + "delete failed: " + f.getName());
        }
    }
}
