package tomato;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;

final class Auth {
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private final String secret;
    Auth(String secret) { this.secret = secret; }

    static byte[] hmac(String key, String data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return m.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    String token(String id, String role) {
        String head = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes());
        String body = B64.encodeToString(Json.write(Map.of("sub", id, "role", role,
                "exp", System.currentTimeMillis() / 1000 + 86400 * 60)).getBytes());
        return head + "." + body + "." + B64.encodeToString(hmac(secret, head + "." + body));
    }

    /** Returns {id, role} or throws 401. */
    String[] verify(String token) {
        try {
            String[] p = token.split("\\.");
            byte[] expected = hmac(secret, p[0] + "." + p[1]);
            if (p.length != 3 || !MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(p[2]))) throw new Exception();
            var c = (Map<?, ?>) Json.parse(new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8));
            if ((Long) c.get("exp") < System.currentTimeMillis() / 1000) throw new Exception();
            return new String[] {(String) c.get("sub"), (String) c.get("role")};
        } catch (Exception e) { throw new ApiException(401, "unauthorized", "Missing or invalid token"); }
    }

    static String hashPassword(String password, byte[] salt) {
        try {
            var spec = new PBEKeySpec(password.toCharArray(), salt, 120_000, 256);
            return B64.encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
