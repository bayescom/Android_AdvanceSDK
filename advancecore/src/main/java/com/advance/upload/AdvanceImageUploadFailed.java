package com.advance.upload;

import androidx.annotation.Keep;

import com.bayes.sdk.basic.model.BYBaseModel;

/**
 * 服务端返回的单张失败项。
 */
@Keep
public class AdvanceImageUploadFailed extends BYBaseModel {
    /**
     * 在本次请求中的下标，从 0 起
     */
    public int index = -1;
    public String fileName = "";
    public String error = "";

    @Override
    public String toString() {
        return "AdvanceImageUploadFailed{index=" + index
                + ", fileName='" + fileName + '\''
                + ", error='" + error + '\'' + '}';
    }
}
