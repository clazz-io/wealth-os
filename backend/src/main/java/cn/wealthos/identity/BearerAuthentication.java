package cn.wealthos.identity;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public final class BearerAuthentication extends OncePerRequestFilter {
    public static final String CREDENTIAL_DIGEST = "cn.wealthos.credentialDigest";
    private static final Pattern TOKEN = Pattern.compile("Bearer ([A-Za-z0-9_-]{43})",
        Pattern.CASE_INSENSITIVE);
    private final JdbcTemplate jdbc;

    BearerAuthentication(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                   FilterChain chain) throws IOException, ServletException {
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy",
            "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
        if (request.getServletPath().startsWith("/api/")) {
            response.setHeader("Cache-Control", "no-store");
            String header = request.getHeader("Authorization");
            var match = TOKEN.matcher(header == null ? "" : header);
            byte[] digest = match.matches() ? sha256(match.group(1)) : null;
            boolean panel = request.getServletPath().equals("/api/v1/display");
            String check = panel ? "select wealth.display_space(?) is not null" : "select wealth.authenticate(?) is not null";
            if (digest == null || !Boolean.TRUE.equals(jdbc.queryForObject(check, Boolean.class, digest))) {
                response.setHeader("WWW-Authenticate", "Bearer");
                response.setStatus(401);
                return;
            }
            if (panel) request.setAttribute("display.space", jdbc.queryForObject(
                "select wealth.display_space(?)", java.util.UUID.class, digest));
            request.setAttribute(CREDENTIAL_DIGEST, HexFormat.of().formatHex(panel ? hash(digest) : digest));
        }
        chain.doFilter(request, response);
    }

    private static byte[] sha256(String token) {
        return hash(token.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] hash(byte[] token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
