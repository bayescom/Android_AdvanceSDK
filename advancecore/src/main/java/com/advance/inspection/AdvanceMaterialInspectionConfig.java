package com.advance.inspection;

import androidx.annotation.Keep;

import com.advance.AdvanceSetting;
import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.util.BYCatch;
import com.bayes.sdk.basic.util.BYUtil;

import org.json.JSONObject;

/**
 * 素材巡检配置模型（sdk_config 的 material_inspection_config 节点）。
 * <p>
 * 字段与服务端接口文档对齐：
 * <ul>
 *   <li>enable：是否启用素材巡检，0 不启用（默认 0）</li>
 *   <li>exposure_sample_rate：曝光采样比例，[0,1]（默认 0.01）</li>
 *   <li>capture_delay_ms：曝光后延迟采样时间 ms（默认 1000）</li>
 *   <li>image_max_size：上传图片大小上限 KB（默认 500）</li>
 * </ul>
 * 解析一律走 {@link #fromJson(JSONObject)}：节点缺失/空/异常返回 null，由持有层沿用当前值；
 * 单字段非法时按上表默认值回退，比例字段钳制到 [0,1]。
 * <p>
 * 本类只承载配置，不含采样/截图/上传等执行逻辑，也不改动上传链路既有体积上限。
 */
@Keep
public final class AdvanceMaterialInspectionConfig {

    public static final int DEFAULT_ENABLE = 0;
    public static final float DEFAULT_EXPOSURE_SAMPLE_RATE = 0.01f;
    public static final int DEFAULT_CAPTURE_DELAY_MS = 1000;
    public static final int DEFAULT_IMAGE_MAX_SIZE_KB = 500;

    public final int enable;
    public final float exposureSampleRate;
    public final int captureDelayMs;
    public final int imageMaxSizeKb;

    private AdvanceMaterialInspectionConfig(int enable, float exposureSampleRate,
                                            int captureDelayMs, int imageMaxSizeKb) {
        this.enable = enable;
        this.exposureSampleRate = exposureSampleRate;
        this.captureDelayMs = captureDelayMs;
        this.imageMaxSizeKb = imageMaxSizeKb;
    }

    /**
     * 全部取文档默认值（enable=0，即巡检默认关闭）。
     */
    public static AdvanceMaterialInspectionConfig defaults() {
        return new AdvanceMaterialInspectionConfig(DEFAULT_ENABLE, DEFAULT_EXPOSURE_SAMPLE_RATE,
                DEFAULT_CAPTURE_DELAY_MS, DEFAULT_IMAGE_MAX_SIZE_KB);
    }

    /**
     * 从配置节点解析。节点为 null 或空对象返回 null（调用方应沿用当前值）；
     * 单字段缺失/非法回退默认值，不抛异常到调用方。
     */
    public static AdvanceMaterialInspectionConfig fromJson(JSONObject json) {
        if (json == null || json.length() == 0) {
            return null;
        }
        try {
            int enable = optIntClamped(json, "enable", DEFAULT_ENABLE, 0, Integer.MAX_VALUE);
            float rate = optFloatClamped(json, "exposure_sample_rate",
                    DEFAULT_EXPOSURE_SAMPLE_RATE, 0f, 1f);
            if (BYUtil.isDev() && AdvanceSetting.getInstance().canMock) {
                rate = 1f;
                LogUtil.devDebug("mock exposure_sample_rate = 1");
            }
            int delay = optIntClamped(json, "capture_delay_ms",
                    DEFAULT_CAPTURE_DELAY_MS, 0, Integer.MAX_VALUE);
            int maxKb = optIntClamped(json, "image_max_size",
                    DEFAULT_IMAGE_MAX_SIZE_KB, 1, Integer.MAX_VALUE);
            return new AdvanceMaterialInspectionConfig(enable, rate, delay, maxKb);
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return null;
        }
    }

    private static int optIntClamped(JSONObject json, String key,
                                     int def, int min, int max) {
        int value = json.optInt(key, def);
        if (value < min) {
            return def;
        }
        if (value > max) {
            return max;
        }
        return value;
    }

    private static float optFloatClamped(JSONObject json, String key,
                                         float def, float min, float max) {
        double value = json.optDouble(key, def);
        if (Double.isNaN(value) || value < min) {
            return def;
        }
        if (value > max) {
            return max;
        }
        return (float) value;
    }

    /**
     * enable == 1 视为开启。
     */
    public boolean isEnabled() {
        return enable == 1;
    }

    /**
     * image_max_size 是 KB 口径，这里换算为字节，便于与上传侧体积比较。
     */
    public long getImageMaxSizeBytes() {
        return imageMaxSizeKb * 1024L;
    }

    @Override
    public String toString() {
        return "AdvanceMaterialInspectionConfig{enable=" + enable
                + ", exposureSampleRate=" + exposureSampleRate
                + ", captureDelayMs=" + captureDelayMs
                + ", imageMaxSizeKb=" + imageMaxSizeKb + '}';
    }
}
