package com.example.demo.account;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.regex.Pattern;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

final class AccountPasswords {
    private static final Pattern PASSWORD = Pattern.compile("(?=.*[a-zA-Z])(?=.*[0-9])[a-zA-Z0-9]{12,}");
    private static final BCryptPasswordEncoder BCRYPT = new BCryptPasswordEncoder(
            BCryptPasswordEncoder.BCryptVersion.$2Y, 12);
    // Equalize the dominant credential check when a submitted username does not exist.
    private static final String MISSING_ACCOUNT_HASH = "$2y$12$92IXUNpkjO0rOQ5byMi.Ye4oKoEa3Ro9llC/.og/at2uheWG/igi.";

    private AccountPasswords() {}

    static String hash(String password) {
        if (password == null || !PASSWORD.matcher(password).matches()) {
            throw new ApiFailure(422, "password_invalid");
        }
        return BCRYPT.encode(material(password));
    }

    static boolean matches(String password, String hash) {
        if (password == null) {
            return false;
        }
        return BCRYPT.matches(material(password), hash == null ? MISSING_ACCOUNT_HASH : hash);
    }

    private static String material(String password) {
        // Existing PHP accounts use bcrypt(base64(sha384(password))) including the entire password.
        try {
            byte[] digest = MessageDigest.getInstance("SHA-384").digest(password.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
