package com.xzjgitgit.dytv.net;

import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Map;

/** Binds server-issued tickets to a device key and to the session that received them. */
final class TicketGuard {
    private static final String CLIENT_COOKIE = "bd_ticket_guard_client_data";
    private static final String SERVER_COOKIE = "bd_ticket_guard_server_data";
    private final CookieStore cookies;
    private JSONObject pending;
    private String serverCert;
    private String clientCert;

    TicketGuard(CookieStore cookies) {
        this.cookies = cookies;
    }

    synchronized void prepareLogin() throws Exception {
        pending = null;
        serverCert = null;
        clientCert = null;
        // Preserve any existing ticket_guard / server_data until a new QR login succeeds.
        JSONObject data = new JSONObject()
                .put("bd-ticket-guard-version", 2)
                .put("bd-ticket-guard-iteration-version", 1)
                .put("bd-ticket-guard-ree-public-key", publicPoint())
                .put("bd-ticket-guard-web-version", 2);
        cookies.put(CLIENT_COOKIE, Http.enc(base64(data.toString().getBytes(StandardCharsets.UTF_8))));
        cookies.put("bd_ticket_guard_client_web_domain", "2");
    }

    synchronized void capture(Http.Resp response) {
        String raw = response == null ? null : response.header("bd-ticket-guard-server-data");
        if (raw == null || raw.isEmpty()) raw = cookies.get(SERVER_COOKIE);
        JSONObject data = parseServerData(raw);
        if (data != null) {
            pending = data;
        }
    }

    private static JSONObject parseServerData(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            String encoded = URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8");
            byte[] decoded = decodeBase64(encoded);
            if (decoded == null) return null;
            JSONObject data = new JSONObject(new String(decoded, StandardCharsets.UTF_8));
            if (!data.optString("ticket").isEmpty() && !data.optString("ts_sign").isEmpty()) {
                return data;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static byte[] decodeBase64(String encoded) {
        if (encoded == null || encoded.isEmpty()) return null;
        try {
            return Base64.decode(encoded, Base64.DEFAULT);
        } catch (Exception ignored) {
            try {
                String norm = encoded.replace('-', '+').replace('_', '/');
                return Base64.decode(norm, Base64.DEFAULT);
            } catch (Exception ignored2) {
                return null;
            }
        }
    }

    synchronized boolean hasTicket() {
        if (pending != null) return true;
        String saved = cookies.readTicket();
        if (saved != null && !saved.isEmpty()) return true;
        return parseServerData(cookies.get(SERVER_COOKIE)) != null;
    }

    synchronized boolean hasPendingTicket() {
        return pending != null;
    }

    synchronized boolean finishLogin() {
        if (pending == null) {
            pending = parseServerData(cookies.get(SERVER_COOKIE));
        }
        if (pending == null) return false;
        try {
            String session = sessionFingerprint();
            if (session.isEmpty()) return false;
            pending.put("session", session);
            pending.put("private_key", ecKey().optString("priv"));
            if (serverCert != null && !serverCert.isEmpty()) pending.put("server_cert", serverCert);
            if (clientCert != null && !clientCert.isEmpty()) pending.put("client_cert", clientCert);
            cookies.saveTicket(pending.toString());
            pending = null;
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    synchronized void clear() {
        pending = null;
        serverCert = null;
        clientCert = null;
        cookies.saveTicket(null);
    }

    /** 切换已保存账号后清空内存态缓存，强制从新恢复的 CookieStore 读取对应账号的票据与证书。 */
    synchronized void reloadFromCookies() {
        pending = null;
        serverCert = null;
        clientCert = null;
    }

    private static byte[] concatBytes(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    synchronized Map<String, String> headers(String path) throws Exception {
        String saved = cookies.readTicket();
        JSONObject data = saved == null ? null : new JSONObject(saved);
        if (data == null) {
            JSONObject fromCookie = parseServerData(cookies.get(SERVER_COOKIE));
            if (fromCookie != null) {
                pending = fromCookie;
                finishLogin();
                saved = cookies.readTicket();
                if (saved != null) data = new JSONObject(saved);
            }
        }
        if (data == null) throw new IOException("当前登录会话缺少抖音凭证");
        String session = sessionFingerprint();
        if (session.isEmpty()) {
            throw new IOException("当前会话未登录，请重新登录");
        }
        if (!session.equals(data.optString("session"))) {
            // Session cookie rotated after login: re-bind stored ticket if cookie server_data exists.
            JSONObject refreshed = parseServerData(cookies.get(SERVER_COOKIE));
            if (refreshed != null) {
                pending = refreshed;
                finishLogin();
                data = new JSONObject(cookies.readTicket());
            } else {
                data.put("session", session);
                cookies.saveTicket(data.toString());
            }
        }
        String tsSign = data.getString("ts_sign");
        long now = System.currentTimeMillis() / 1000L;
        String payload = "ticket=" + data.getString("ticket") + "&path=" + path + "&timestamp=" + now;

        // 使用登录时通过 bd_ticket_guard_client_data 绑定的 ECDSA P-256 密钥签名 (sign_type=0)。
        // 抖音服务端校验 ASN.1 DER 格式（Base64 以 MEQC/MEUC 开头），Java SHA256withECDSA 原生输出即为 DER，不可转 raw。
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(privateKey());
        signature.update(payload.getBytes(StandardCharsets.UTF_8));
        String reqSign = base64(signature.sign());

        JSONObject client = new JSONObject().put("ts_sign", tsSign)
                .put("req_content", "ticket,path,timestamp")
                .put("req_sign", reqSign).put("timestamp", now);
        Map<String, String> headers = publicHeaders(tsSign, "0");
        headers.put("bd-ticket-guard-client-data", base64(client.toString().getBytes(StandardCharsets.UTF_8)));
        return headers;
    }

    synchronized Map<String, String> publicHeaders() {
        String saved = cookies.readTicket();
        String tsSign = "";
        try {
            if (saved != null) tsSign = new JSONObject(saved).optString("ts_sign");
        } catch (Exception ignored) {}
        return publicHeaders(tsSign, "0");
    }

    private Map<String, String> publicHeaders(String tsSign, String signType) {
        return Http.map("bd-ticket-guard-ree-public-key", publicPoint(),
                "bd-ticket-guard-version", "2",
                "bd-ticket-guard-iteration-version", "1",
                "bd-ticket-guard-web-version", tsSign.startsWith("ts.1") ? "1" : "2",
                "bd-ticket-guard-web-sign-type", signType);
    }

    private String sessionFingerprint() throws Exception {
        String sid = cookies.get("sessionid");
        if (sid == null || sid.isEmpty()) sid = cookies.get("sessionid_ss");
        if (sid == null || sid.isEmpty()) return "";
        return base64(MessageDigest.getInstance("SHA-256").digest(sid.getBytes(StandardCharsets.UTF_8)));
    }

    /** Software EC P-256 keypair persisted in prefs (AndroidKeyStore lacks ECDH). */
    private synchronized JSONObject ecKey() throws Exception {
        String raw = cookies.readEcKey();
        if (raw != null) {
            try {
                JSONObject existing = new JSONObject(raw);
                String priv = existing.optString("priv");
                String pub = existing.optString("pub");
                if (!priv.isEmpty() && !pub.isEmpty()) {
                    if (existing.optString("spki").isEmpty()) {
                        byte[] point = Base64.decode(pub, Base64.DEFAULT);
                        if (point.length == 65) {
                            byte[] prefix = {
                                    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, (byte) 0x86,
                                    0x48, (byte) 0xce, 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
                                    (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x03, 0x01, 0x07,
                                    0x03, 0x42, 0x00
                            };
                            existing.put("spki", base64(concatBytes(prefix, point)));
                            cookies.saveEcKey(existing.toString());
                        }
                    }
                    if (!existing.optString("spki").isEmpty()) return existing;
                }
            } catch (Exception ignored) {}
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = generator.generateKeyPair();
        JSONObject key = new JSONObject()
                .put("priv", base64(pair.getPrivate().getEncoded()))
                .put("pub", base64(uncompressed(pair.getPublic())))
                .put("spki", base64(pair.getPublic().getEncoded()));
        cookies.saveEcKey(key.toString());
        return key;
    }

    private PrivateKey privateKey() throws Exception {
        JSONObject key = ecKey();
        byte[] pkcs8 = Base64.decode(key.getString("priv"), Base64.DEFAULT);
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
    }

    private String publicPoint() {
        try {
            return ecKey().optString("pub");
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] uncompressed(PublicKey pub) {
        java.security.spec.ECPoint w = ((ECPublicKey) pub).getW();
        byte[] point = new byte[65];
        point[0] = 4;
        coordinates(w.getAffineX().toByteArray(), point, 1);
        coordinates(w.getAffineY().toByteArray(), point, 33);
        return point;
    }

    private static void coordinates(byte[] signed, byte[] point, int start) {
        int length = Math.min(32, signed.length);
        System.arraycopy(signed, signed.length - length, point, start + 32 - length, length);
    }

    private static String base64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }
}
