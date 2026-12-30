package dev.hizpo.companion;

import android.content.Context;
import android.content.SharedPreferences;

import okhttp3.Request;

public final class Prefs {
    private static final String NAME = "car_bridge_prefs";
    public static final String DEFAULT_BRIDGE_URL = "https://headunit.ture.fish";
    public static final String DEFAULT_T3_URL = "https://t3.ture.fish";

    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public String getBridgeUrl() {
        String u = sp.getString("bridge_url", DEFAULT_BRIDGE_URL);
        if (u == null || u.trim().isEmpty()) return DEFAULT_BRIDGE_URL;
        return u.trim().replaceAll("/+$", "");
    }

    public void setBridgeUrl(String url) {
        sp.edit().putString("bridge_url", url == null ? DEFAULT_BRIDGE_URL : url.trim().replaceAll("/+$", "")).apply();
    }

    public String getT3Url() {
        String u = sp.getString("t3_url", DEFAULT_T3_URL);
        if (u == null || u.trim().isEmpty()) return DEFAULT_T3_URL;
        return u.trim().replaceAll("/+$", "");
    }

    public void setT3Url(String url) {
        sp.edit().putString("t3_url", url == null ? DEFAULT_T3_URL : url.trim().replaceAll("/+$", "")).apply();
    }

    public String getToken() {
        String t = sp.getString("token", "");
        return t == null ? "" : t.trim();
    }

    public void setToken(String token) {
        sp.edit().putString("token", token == null ? "" : token.trim()).apply();
    }

    public String getCfClientId() {
        String v = sp.getString("cf_client_id", "");
        return v == null ? "" : v.trim();
    }

    public String getCfClientSecret() {
        String v = sp.getString("cf_client_secret", "");
        return v == null ? "" : v.trim();
    }

    public void setCfAccess(String clientId, String clientSecret) {
        sp.edit()
                .putString("cf_client_id", clientId == null ? "" : clientId.trim())
                .putString("cf_client_secret", clientSecret == null ? "" : clientSecret.trim())
                .apply();
    }

    /** Attaches Bearer token + optional Cloudflare Access Service Token headers to any bridge request. */
    public Request.Builder applyAuthHeaders(Request.Builder rb) {
        String tok = getToken();
        if (!tok.isEmpty()) rb.header("Authorization", "Bearer " + tok);
        String cfId = getCfClientId();
        String cfSec = getCfClientSecret();
        if (!cfId.isEmpty() && !cfSec.isEmpty()) {
            rb.header("CF-Access-Client-Id", cfId);
            rb.header("CF-Access-Client-Secret", cfSec);
        }
        return rb;
    }

    public String getHeadUnitIpOverride() {
        String ip = sp.getString("hu_ip_override", "");
        return ip == null ? "" : ip.trim();
    }

    public void setHeadUnitIpOverride(String ip) {
        sp.edit().putString("hu_ip_override", ip == null ? "" : ip.trim()).apply();
    }

    public String getProvider() {
        return sp.getString("provider", "antigravity");
    }

    public String getModel() {
        return sp.getString("model", "gemini-4-neon");
    }

    public void setModel(String provider, String model) {
        sp.edit().putString("provider", provider).putString("model", model).apply();
    }

    public String getWorkspaceMode() {
        return sp.getString("workspace_mode", "direct");
    }

    public void setWorkspaceMode(String mode) {
        sp.edit().putString("workspace_mode", mode).apply();
    }
}
