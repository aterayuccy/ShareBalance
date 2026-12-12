package com.example.demo.account;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.WebUtils;


@RestController
@RequestMapping("/api/account")
public class AccountController {
    private static final Logger LOG = LoggerFactory.getLogger(AccountController.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SESSION_KEY = AccountController.class.getName() + ".login";
    private static final Set<String> PORTFOLIO_READS = Set.of("portfolios", "portfolio-get", "portfolio");
    private static final Pattern USERNAME = Pattern.compile("[\\p{L}\\p{N}._-]{1,40}");
    private static final int BODY_LIMIT = 65536;

    private final SqliteStore store;
    private final PortfolioService portfolios;
    private final AccountAttempts attempts;
    private final ObjectReader reader;

    AccountController(SqliteStore store, PortfolioService portfolios, AccountAttempts attempts, ObjectMapper mapper) {
        this.store = store;
        this.portfolios = portfolios;
        this.attempts = attempts;
        this.reader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    private record Login(Long id, long version, String csrf) {}
    public record AccountView(Long accountId, String username, String csrf) {}

    @RequestMapping
    public Object handle(@RequestParam(defaultValue = "session") String action,
                         @RequestParam(required = false) String id,
                         HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        HttpSession session = request.getSession();
        synchronized (WebUtils.getSessionMutex(session)) {
            Login login = (Login) session.getAttribute(SESSION_KEY);
            if (login == null) {
                login = setLogin(session, null);
            }
            SqliteStore.Account account = null;
            if (login.id() != null) {
                account = store.findAccount(login.id());
                if (account == null || account.version() != login.version()) {
                    account = null;
                    request.changeSessionId();
                    login = setLogin(session, null);
                }
            }
            if ("GET".equals(request.getMethod())) {
                if ("session".equals(action)) {
                    return view(account, login);
                }
                if (PORTFOLIO_READS.contains(action)) {
                    requireAccount(account);
                    verifyCsrf(login, request);
                    return portfolios.get(account.id(), action, id);
                }
            }
            if (!"POST".equals(request.getMethod())) {
                throw new ApiFailure(405, "request_invalid");
            }
            verifyCsrf(login, request);
            return post(action, readBody(request), account, request);
        }
    }

    private Object post(String action, JsonNode body, SqliteStore.Account account, HttpServletRequest request) {
        if ("register".equals(action)) {
            attempts.limit("register", request.getRemoteAddr(), 15);
            String name = username(body);
            String hash = AccountPasswords.hash(text(body, "password"));
            return rotate(request, store.createAccount(name, hash));
        }
        if ("login".equals(action) || "sign-in".equals(action)) {
            return signIn(body, request, "sign-in".equals(action));
        }
        requireAccount(account);
        return switch (action) {
            case "portfolio", "portfolio-save", "portfolio-rename", "portfolio-delete" ->
                    portfolios.post(account, action, body);
            case "logout" -> rotate(request, null);
            case "rename", "password", "delete" -> manage(action, body, account, request);
            default -> throw new ApiFailure(400, "request_invalid");
        };
    }

    private AccountView signIn(JsonNode body, HttpServletRequest request, boolean registerIfNew) {
        attempts.limit("authenticate", request.getRemoteAddr(), 40);
        String name = username(body);
        String password = text(body, "password");
        var found = store.findUsername(name);
        if (registerIfNew && found == null) {
            attempts.limit("register", request.getRemoteAddr(), 15);
            String hash = AccountPasswords.hash(password);
            try {
                return rotate(request, store.createAccount(name, hash));
            } catch (ApiFailure failure) {
                if (failure.status() != 409) throw failure;
                // Another request claimed the name while we hashed. Verify the winner's password.
                found = store.findUsername(name);
            }
        }
        if (!AccountPasswords.matches(password, found == null ? null : found.passwordHash()) || found == null) {
            throw new ApiFailure(401, "credentials_invalid");
        }
        return rotate(request, found);
    }

    private AccountView manage(String action, JsonNode body, SqliteStore.Account account,
                               HttpServletRequest request) {
        attempts.limit("authenticate", request.getRemoteAddr(), 40);
        if (!AccountPasswords.matches(text(body, "currentPassword"), account.passwordHash())) {
            throw new ApiFailure(403, "current_password_invalid");
        }
        return switch (action) {
            case "rename" -> rotate(request, store.renameAccount(account, username(body)));
            case "password" -> rotate(request, store.changePassword(account, AccountPasswords.hash(text(body, "newPassword"))));
            case "delete" -> {
                store.deleteAccount(account);
                yield rotate(request, null);
            }
            default -> throw new IllegalStateException();
        };
    }

    private JsonNode readBody(HttpServletRequest request) throws IOException {
        String type = request.getContentType();
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
            throw new ApiFailure(415, "request_invalid");
        }
        byte[] bytes = request.getInputStream().readNBytes(BODY_LIMIT + 1);
        if (bytes.length > BODY_LIMIT) {
            throw new ApiFailure(413, "request_invalid");
        }
        try {
            JsonNode body = reader.readValue(bytes);
            if (body == null || !body.isObject()) throw new ApiFailure(400, "request_invalid");
            return body;
        } catch (JsonProcessingException e) {
            throw new ApiFailure(400, "request_invalid");
        }
    }

    private static String text(JsonNode body, String key) {
        return body.path(key).textValue();
    }

    private static String username(JsonNode body) {
        String name = text(body, "username");
        if (name == null || !USERNAME.matcher(name.trim()).matches()) {
            throw new ApiFailure(422, "username_invalid");
        }
        return name.trim();
    }

    private static void requireAccount(SqliteStore.Account account) {
        if (account == null) throw new ApiFailure(401, "auth_required");
    }

    private static void verifyCsrf(Login login, HttpServletRequest request) {
        String supplied = request.getHeader("X-CSRF-Token");
        if (supplied == null || !MessageDigest.isEqual(login.csrf().getBytes(StandardCharsets.US_ASCII),
                supplied.getBytes(StandardCharsets.US_ASCII))) {
            throw new ApiFailure(403, "csrf_invalid");
        }
    }

    private static Login setLogin(HttpSession session, SqliteStore.Account account) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        Login login = new Login(account == null ? null : account.id(), account == null ? 0 : account.version(),
                HexFormat.of().formatHex(bytes));
        session.setAttribute(SESSION_KEY, login);
        return login;
    }

    private static AccountView rotate(HttpServletRequest request, SqliteStore.Account account) {
        request.changeSessionId();
        return view(account, setLogin(request.getSession(), account));
    }

    private static AccountView view(SqliteStore.Account account, Login login) {
        return new AccountView(login.id(), account == null ? null : account.username(), login.csrf());
    }

    @ExceptionHandler(ApiFailure.class)
    public ResponseEntity<Map<String, String>> invalid(ApiFailure error) {
        return ResponseEntity.status(error.status()).body(Map.of("error", error.getMessage()));
    }

    @ExceptionHandler(SqliteStore.Unavailable.class)
    public ResponseEntity<Map<String, String>> unavailable(SqliteStore.Unavailable error) {
        LOG.warn("Account database unavailable ({})", error.getClass().getSimpleName());
        return ResponseEntity.status(503).body(Map.of("error", "server_error"));
    }
}
