package com.advance.inspection;

import android.graphics.Bitmap;

import androidx.annotation.Keep;

import com.bayes.sdk.basic.util.BYCatch;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 素材图片去重（进程内存）。
 * <p>
 * 只保存"已成功上报 sdk_audit 的图"的 pHash 指纹；新图采集后先算 pHash，
 * 与集合中任一指纹的汉明距离 ≤ 阈值即判定高度相似，跳过上报（v0.3 用户口径）。
 * <p>
 * pHash 算法：缩放到 32×32 灰度 → 二维 DCT → 取左上 8×8 低频 → 以中位数为阈值
 * 生成 64 bit 指纹。阈值默认 5/64，属于经验值，需真机样本校准后调整。
 * <p>
 * 内存上限：最多 {@link #MAX_ENTRIES} 条，超出按插入顺序淘汰最旧的；进程重启清空（不持久化）。
 * 线程安全：所有公开方法 synchronized。
 */
@Keep
public final class AdvanceMaterialInspectionDeduplicator {

    private static final int HASH_SIZE = 8;
    private static final int RESIZE = 32;
    private static final int MAX_ENTRIES = 256;
    private static final int DEFAULT_HAMMING_THRESHOLD = 5;

    private final LinkedHashMap<Long, Boolean> fingerprints =
            new LinkedHashMap<Long, Boolean>(MAX_ENTRIES, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
                    return size() > MAX_ENTRIES;
                }
            };

    /**
     * 已上报图的指纹数（诊断用）
     */
    public synchronized int size() {
        return fingerprints.size();
    }

    /**
     * 注册一张已成功上报的图。
     */
    public synchronized void register(Bitmap bitmap) {
        long hash = phash(bitmap);
        if (hash != Long.MIN_VALUE) {
            fingerprints.put(hash, Boolean.TRUE);
        }
    }

    /**
     * 从 JPEG 字节注册一张已成功上报的图（上报成功回调用，避免解码大图常驻）。
     */
    public synchronized void registerFromBytes(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) {
            return;
        }
        Bitmap bmp = null;
        try {
            bmp = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            register(bmp);
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    /**
     * 判断字节图是否与已上报图相似（供采集后、入队前判定）。
     */
    public synchronized boolean isSimilarBytes(byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0 || fingerprints.isEmpty()) {
            return false;
        }
        Bitmap bmp = null;
        try {
            bmp = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            return isSimilarToReported(bmp);
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return false;
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    /**
     * 判断新图是否与已上报图高度相似。
     *
     * @return true 表示相似（应跳过上报）；集合为空或计算失败返回 false（不误杀）
     */
    public synchronized boolean isSimilarToReported(Bitmap bitmap) {
        if (fingerprints.isEmpty()) {
            return false;
        }
        long hash = phash(bitmap);
        if (hash == Long.MIN_VALUE) {
            return false;
        }
        Iterator<Long> it = fingerprints.keySet().iterator();
        while (it.hasNext()) {
            if (hammingDistance(hash, it.next()) <= DEFAULT_HAMMING_THRESHOLD) {
                return true;
            }
        }
        return false;
    }

    /**
     * 会话内帧间去重：判断 hash 是否与给定 hash 集合中任一高度相似。
     * 与全局 fingerprints 隔离，仅用于一次巡检会话的多帧互比（不写全局库）。
     */
    static boolean isSimilarToHashes(long hash, List<Long> hashes) {
        if (hash == Long.MIN_VALUE || hashes == null || hashes.isEmpty()) {
            return false;
        }
        for (Long h : hashes) {
            if (h != null && hammingDistance(hash, h) <= DEFAULT_HAMMING_THRESHOLD) {
                return true;
            }
        }
        return false;
    }

    /**
     * 诊断用：返回 pHash 计算是否成功（Long.MIN_VALUE 作为失败哨兵）
     */
    static long phash(Bitmap src) {
        if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
            return Long.MIN_VALUE;
        }
        try {
            Bitmap small = Bitmap.createScaledBitmap(src, RESIZE, RESIZE, true);
            if (small == null) {
                return Long.MIN_VALUE;
            }
            int[] gray = new int[RESIZE * RESIZE];
            for (int y = 0; y < RESIZE; y++) {
                for (int x = 0; x < RESIZE; x++) {
                    int c = small.getPixel(x, y);
                    int r = (c >> 16) & 0xFF;
                    int g = (c >> 8) & 0xFF;
                    int b = c & 0xFF;
                    gray[y * RESIZE + x] = (int) (0.299f * r + 0.587f * g + 0.114f * b);
                }
            }
            small.recycle();

            // DCT 低频 8x8
            double[][] dct = new double[HASH_SIZE][HASH_SIZE];
            for (int v = 0; v < HASH_SIZE; v++) {
                for (int u = 0; u < HASH_SIZE; u++) {
                    double sum = 0;
                    for (int y = 0; y < RESIZE; y++) {
                        for (int x = 0; x < RESIZE; x++) {
                            double cosX = Math.cos((2.0 * x + 1) * u * Math.PI / (2 * RESIZE));
                            double cosY = Math.cos((2.0 * y + 1) * v * Math.PI / (2 * RESIZE));
                            sum += gray[y * RESIZE + x] * cosX * cosY;
                        }
                    }
                    dct[v][u] = sum;
                }
            }

            double total = 0;
            for (int v = 0; v < HASH_SIZE; v++) {
                for (int u = 0; u < HASH_SIZE; u++) {
                    total += dct[v][u];
                }
            }
            double median = total / (HASH_SIZE * HASH_SIZE);

            long hash = 0;
            for (int v = 0; v < HASH_SIZE; v++) {
                for (int u = 0; u < HASH_SIZE; u++) {
                    hash = (hash << 1) | (dct[v][u] > median ? 1L : 0L);
                }
            }
            return hash;
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return Long.MIN_VALUE;
        }
    }

    static int hammingDistance(long a, long b) {
        return Long.bitCount(a ^ b);
    }
}
