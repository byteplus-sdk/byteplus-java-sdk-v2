package com.byteplus.interceptor;

import com.squareup.okhttp.Response;
import com.byteplus.ApiException;

import java.lang.reflect.Type;

public class DeserializedResponseInterceptor implements ResponseInterceptor {

    public final static String name = "volcengine-deserialized-response-interceptor";

    @Override
    public String name() {
        return name;
    }

    @Override
    public InterceptorContext intercept(InterceptorContext context) throws ApiException {
        Response response = context.getResponseContext().getOriginalResponse();
        Type returnType = context.getResponseContext().getReturnType();
        boolean common = context.getResponseContext().isCommon();
        com.byteplus.ResponseDetails[] snapshot = new com.byteplus.ResponseDetails[1];
        context.getResponseContext().setResponseDetails(null);
        Object data;
        if (context.getApiClient().getClass() == com.byteplus.ApiClient.class) {
            data = context.getApiClient().handleResponseWithDetails(response, returnType, snapshot, common);
        } else {
            // Retain existing subclass override dispatch.
            data = context.getApiClient().handleResponse(response, returnType, common);
        }
        context.getResponseContext().setResponseDetails(snapshot[0]);
        context.getResponseContext().setData(data);
        return null;
    }
}
