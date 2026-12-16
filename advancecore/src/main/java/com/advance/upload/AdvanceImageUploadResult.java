package com.advance.upload;

import androidx.annotation.Keep;

import com.bayes.sdk.basic.model.BYBaseModel;

import java.util.ArrayList;
import java.util.List;

/**
 * 图片上传结果。
 * <p>
 * 服务端 `urls` 只包含成功项，`failed[].index` 从 0 起。这里会把两者还原成
 * {@link #itemResults}（与请求入参下标一一对应）；若 urls 数量与「总数 - 失败数」
 * 不一致，说明顺序假设不成立，则不做映射并置 {@link #mappingSkipped}。
 */
@Keep
public class AdvanceImageUploadResult extends BYBaseModel {

    public static final String MSG_SUCCESS = "SUCCESS";
    public static final String MSG_PARTIAL_SUCCESS = "PARTIAL_SUCCESS";
    public static final String MSG_ALL_FAILED = "ALL_FAILED";

    /**
     * true 表示被本地规则拦下，没有发出请求
     */
    public boolean clientRejected;
    public String clientMessage = "";

    public int httpCode = -1;
    public long costMs;
    public String rawBody = "";
    /**
     * 传输层/解析层错误描述，非空即代表本次不可用
     */
    public String transportError;
    public boolean parseFailed;

    public int code = -1;
    public String msg = "";
    public int total;
    public int successCount;
    public int failCount;

    /**
     * 服务端原始 urls（仅成功项，顺序未做任何加工）
     */
    public final List<String> urls = new ArrayList<>();
    public final List<AdvanceImageUploadFailed> failed = new ArrayList<>();
    /**
     * 按下标还原后的逐张结果；mappingSkipped 时为空
     */
    public final List<ItemResult> itemResults = new ArrayList<>();
    public boolean mappingSkipped;
    /**
     * 本次实际提交的文件名，按入参顺序
     */
    public final List<String> requestFileNames = new ArrayList<>();

    public boolean isAllSuccess() {
        return !clientRejected && transportError == null && !parseFailed
                && MSG_SUCCESS.equals(msg) && failCount == 0;
    }

    public boolean isPartialSuccess() {
        return !clientRejected && transportError == null && !parseFailed
                && MSG_PARTIAL_SUCCESS.equals(msg);
    }

    /**
     * 取需要重传的入参（供业务侧二次上传）。
     * 客户端校验拦截时返回全部入参；正常响应时按失败下标取。
     */
    public List<AdvanceImageUploadItem> getRetryableItems(List<AdvanceImageUploadItem> origin) {
        List<AdvanceImageUploadItem> retry = new ArrayList<>();
        if (origin == null) {
            return retry;
        }
        if (clientRejected) {
            retry.addAll(origin);
            return retry;
        }
        if (mappingSkipped || itemResults.isEmpty()) {
            return retry;
        }
        for (ItemResult item : itemResults) {
            if (!item.success && item.index >= 0 && item.index < origin.size()) {
                retry.add(origin.get(item.index));
            }
        }
        return retry;
    }

    @Keep
    public static class ItemResult extends BYBaseModel {
        public int index;
        public String fileName = "";
        public boolean success;
        public String url;
        public String error;

        @Override
        public String toString() {
            return "ItemResult{index=" + index
                    + ", fileName='" + fileName + '\''
                    + ", success=" + success
                    + ", url='" + url + '\''
                    + ", error='" + error + '\'' + '}';
        }
    }
}
