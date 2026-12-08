package com.modules.authmodule.request;

/** Corpo di POST /api/auth/public/sso/exchange. */
public class SsoExchangeRequest {
    private String code;

    public SsoExchangeRequest() {
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }
}
