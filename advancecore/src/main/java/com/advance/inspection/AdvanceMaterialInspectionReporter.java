package com.advance.inspection;

import android.content.Context;

import androidx.annotation.Keep;

import com.advance.upload.AdvanceImageUploadCallBack;
import com.advance.upload.AdvanceImageUploadConfig;
import com.advance.upload.AdvanceImageUploadItem;
import com.advance.upload.AdvanceImageUploadResult;
import com.advance.upload.AdvanceImageUploader;
import com.advance.utils.LogUtil;
import com.bayes.sdk.basic.net.BYNetRequest;
import com.bayes.sdk.basic.net.BYReqCallBack;
import com.bayes.sdk.basic.net.BYReqModel;
import com.bayes.sdk.basic.util.BYCatch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 素材上报：upload_images 传图拿 OSS 链接 → sdk_audit JSON 上报元数据（两步，Q1 定稿）。
 * <p>
 * 一期不做逐条确认（Q8）：按 sdk_audit 返回的全局 code==1 判定整批成功；成功才删队列记录、
 * 才把 pHash 指纹登记进去重集合。失败保留记录待下次重传。
 */
@Keep
public final class AdvanceMaterialInspectionReporter {

    private static final String TAG = "[AdvMaterialReporter] ";
    private static final String URL_HTTP = "http://cruiser.bayescom.cn/sdk_audit";
    private static final String URL_HTTPS = "https://cruiser.bayescom.cn/sdk_audit";
    private static final int DAILY_MAX_IMAGES = 50;
    private static final long DAILY_MAX_BYTES = 10L * 1024 * 1024;

    private static String sBudgetDay = "";
    private static int sBudgetImages;
    private static long sBudgetBytes;

    private AdvanceMaterialInspectionReporter() {
    }

    /**
     * 上报一批记录。
     *
     * @param queue    队列，成功项会被移除
     * @param dedup    pHash 去重集合，成功项会登记指纹
     * @param records  待上报记录（每条含 jpeg 字节与元数据 meta，meta 里放快照字段）
     * @param useHttps 是否用 https
     */
    public static void report(final Context context, final AdvanceMaterialInspectionQueue queue,
                              final AdvanceMaterialInspectionDeduplicator dedup,
                                              final List<AdvanceMaterialInspectionQueue.Record> records,
                                              final boolean useHttps) {
        if (records == null || records.isEmpty()) {
            return;
        }
        LogUtil.devDebug(TAG + "report in: records=" + records.size());
        try {
            // 日预算：简单进程内计数（重启重置，一期不做持久化）
            final List<AdvanceMaterialInspectionQueue.Record> batch = applyDailyBudget(records);
            if (batch.isEmpty()) {
                LogUtil.devDebug(TAG + "daily budget exhausted, skip report");
                return;
            }
            if (batch.size() < records.size()) {
                LogUtil.devDebug(TAG + "daily budget trimmed: " + records.size() + " -> " + batch.size());
            }

            // 第一步：把图片上传拿 url（自渲染素材链接场景由调用方直接把 url 放进 meta.image_urls，跳过此步）
            final List<AdvanceMaterialInspectionQueue.Record> needUpload = new ArrayList<>();
            final List<AdvanceMaterialInspectionQueue.Record> linkOnly = new ArrayList<>();
            for (AdvanceMaterialInspectionQueue.Record r : batch) {
                if (r.meta != null && r.meta.has("image_urls") && r.meta.optJSONArray("image_urls") != null) {
                    linkOnly.add(r);
                } else {
                    needUpload.add(r);
                }
            }
            LogUtil.devDebug(TAG + "split batch: needUpload=" + needUpload.size()
                    + ", linkOnly=" + linkOnly.size());
            if (needUpload.isEmpty()) {
                doReport(context, queue, dedup, batch, useHttps, null);
                return;
            }

            List<AdvanceImageUploadItem> items = new ArrayList<>();
            for (AdvanceMaterialInspectionQueue.Record r : needUpload) {
                String name = r.sampleId + ".jpg";
                items.add(AdvanceImageUploadItem.fromBytes(r.jpeg, name));
            }
            AdvanceImageUploader.upload(context, items, new AdvanceImageUploadConfig(),
                    new AdvanceImageUploadCallBack() {
                        @Override
                        public void onSuccess(AdvanceImageUploadResult result) {
                            try {
                                List<String> urls = result != null ? result.urls : null;
                                LogUtil.devDebug(TAG + "upload_images ok: asked=" + needUpload.size()
                                        + ", urls=" + (urls == null ? 0 : urls.size()));
                                // 把拿到的 url 按 needUpload 顺序写回各条 meta
                                for (int i = 0; i < needUpload.size(); i++) {
                                    AdvanceMaterialInspectionQueue.Record r = needUpload.get(i);
                                    JSONArray arr = new JSONArray();
                                    if (urls != null && i < urls.size()) {
                                        arr.put(urls.get(i));
                                    }
                                    if (r.meta != null) {
                                        r.meta.put("image_urls", arr);
                                    }
                                }
                                doReport(context, queue, dedup, batch, useHttps, result);
                            } catch (Throwable e) {
                                BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                            }
                        }

                        @Override
                        public void onFailed(int code, String reason) {
                            LogUtil.devDebug(TAG + "upload_images failed code=" + code + ", reason=" + reason);
                        }
                    });
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    /** 第二步：sdk_audit JSON 上报。 */
    private static void doReport(Context context, final AdvanceMaterialInspectionQueue queue,
                                 final AdvanceMaterialInspectionDeduplicator dedup,
                                 final List<AdvanceMaterialInspectionQueue.Record> batch,
                                 boolean useHttps, AdvanceImageUploadResult uploadResult) {
        try {
            // 过滤掉没有 image_urls 的记录（上传失败项不上报）
            final List<AdvanceMaterialInspectionQueue.Record> valid = new ArrayList<>();
            for (AdvanceMaterialInspectionQueue.Record r : batch) {
                JSONArray urls = r.meta == null ? null : r.meta.optJSONArray("image_urls");
                if (urls != null && urls.length() > 0) {
                    valid.add(r);
                } else {
                    LogUtil.devDebug(TAG + "skip record without image_urls: " + r.sampleId);
                }
            }
            if (valid.isEmpty()) {
                return;
            }

            JSONArray samples = new JSONArray();
            for (AdvanceMaterialInspectionQueue.Record r : valid) {
                samples.put(r.meta);
            }
            JSONObject body = new JSONObject();
            body.put("samples", samples);

            StringBuilder sampleIds = new StringBuilder();
            for (AdvanceMaterialInspectionQueue.Record r : valid) {
                if (sampleIds.length() > 0) {
                    sampleIds.append(",");
                }
                sampleIds.append(r.sampleId);
            }
            LogUtil.devDebug(TAG + "sdk_audit post: samples=" + valid.size()
                    + ", ids=" + sampleIds + ", useHttps=" + useHttps);
            final BYReqModel req = new BYReqModel();
            req.reqUrl = useHttps ? URL_HTTPS : URL_HTTP;
            req.timeoutMs = 15000;
            req.reqBody = body;
            BYNetRequest.post(req, new BYReqCallBack() {
                @Override
                public void onSuccess(String s) {
                    try {
                        int code = parseCode(s);
                        if (code == 1) {
                            for (AdvanceMaterialInspectionQueue.Record r : valid) {
                                queue.remove(r);
                                dedup.registerFromBytes(r.jpeg);
                            }
                            LogUtil.devDebug(TAG + "sdk_audit ok, count=" + valid.size());
                        } else {
                            LogUtil.devDebug(TAG + "sdk_audit code=" + code + ", keep records for retry");
                        }
                    } catch (Throwable e) {
                        BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
                    }
                }

                @Override
                public void onFailed(int i, String s) {
                    LogUtil.devDebug(TAG + "sdk_audit failed code=" + i + ", keep records for retry");
                }
            });
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
        }
    }

    private static synchronized List<AdvanceMaterialInspectionQueue.Record> applyDailyBudget(
            List<AdvanceMaterialInspectionQueue.Record> records) {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        if (!today.equals(sBudgetDay)) {
            sBudgetDay = today;
            sBudgetImages = 0;
            sBudgetBytes = 0;
        }
        List<AdvanceMaterialInspectionQueue.Record> result = new ArrayList<>();
        for (AdvanceMaterialInspectionQueue.Record r : records) {
            long size = r.jpeg == null ? 0 : r.jpeg.length;
            if (sBudgetImages >= DAILY_MAX_IMAGES || sBudgetBytes + size > DAILY_MAX_BYTES) {
                break;
            }
            sBudgetImages++;
            sBudgetBytes += size;
            result.add(r);
        }
        return result;
    }

    private static int parseCode(String s) {
        try {
            if (s == null || s.length() == 0) {
                return -1;
            }
            return new JSONObject(s).optInt("code", -1);
        } catch (Throwable e) {
            BYCatch.onCaught(e, false, BYCatch.LEVEL_WARN);
            return -1;
        }
    }
}
