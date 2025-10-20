package vn.bachhoa.util;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import javax.persistence.Persistence;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class JPAUtil {
    private static final String PERSISTENCE_UNIT_NAME = "bachhoaPU";

    // Lazy-initialized EntityManagerFactory to avoid class-init failures causing container errors
    private static volatile EntityManagerFactory emf = null;

    private static String extractUrlFromPersistenceXml() {
        try (InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream("META-INF/persistence.xml")) {
            if (is == null) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            String xml = sb.toString();
            // Regex: <property name="javax.persistence.jdbc.url" value="..."/>
            Pattern p = Pattern.compile("<property\\s+name\s*=\s*\"javax.persistence.jdbc.url\"\s+value\s*=\s*\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
            Matcher m = p.matcher(xml);
            if (m.find()) return m.group(1);
        } catch (Exception ignored) {
        }
        return null;
    }

    private static EntityManagerFactory buildEntityManagerFactory() {
        try {
            // Allow runtime overrides from environment variables (useful for Render / production)
            Map<String, String> props = new HashMap<>();

            // Common env var names used by hosting providers / pipelines
            String url = System.getenv("JDBC_DATABASE_URL");
            if (url == null) url = System.getenv("DATABASE_URL");
            if (url == null) url = System.getenv("RENDER_DATABASE_URL");
            if (url == null) url = System.getenv("BACHHOA_JDBC_URL");

            boolean forceSsl = "true".equalsIgnoreCase(System.getenv("FORCE_SSL"))
                    || "true".equalsIgnoreCase(System.getenv("RENDER_FORCE_SSL"));

            // If DATABASE_URL not provided, try to read it from persistence.xml on classpath
            if (url == null || url.isEmpty()) {
                String fromXml = extractUrlFromPersistenceXml();
                if (fromXml != null && !fromXml.isEmpty()) {
                    url = fromXml;
                }
            }

            // If DATABASE_URL is in the form postgres://user:pass@host:port/dbname, convert it to JDBC format
            if (url != null && (url.startsWith("postgres://") || url.startsWith("postgresql://"))) {
                try {
                    URI uri = new URI(url);
                    String userInfo = uri.getUserInfo();
                    if (userInfo != null && !userInfo.isEmpty()) {
                        String[] parts = userInfo.split(":", 2);
                        if (parts.length >= 1 && !parts[0].isEmpty()) {
                            // only set user if not already provided via separate env vars
                            if (!props.containsKey("javax.persistence.jdbc.user")) props.put("javax.persistence.jdbc.user", parts[0]);
                        }
                        if (parts.length == 2 && !parts[1].isEmpty()) {
                            if (!props.containsKey("javax.persistence.jdbc.password")) props.put("javax.persistence.jdbc.password", parts[1]);
                        }
                    }
                    String host = uri.getHost();
                    int port = uri.getPort();
                    String path = uri.getPath(); // contains leading '/'
                    String jdbcUrl = "jdbc:postgresql://" + host + (port == -1 ? "" : ":" + port) + path;
                    // Optional: preserve query params if present
                    if (uri.getQuery() != null && !uri.getQuery().isEmpty()) {
                        jdbcUrl += "?" + uri.getQuery();
                    }
                    // If host is Render-managed or FORCE_SSL, ensure sslmode=require when missing
                    if ((host != null && host.contains("render.com")) || forceSsl) {
                        if (!jdbcUrl.contains("sslmode=")) {
                            jdbcUrl += (jdbcUrl.contains("?") ? "&" : "?") + "sslmode=require";
                        }
                    }
                    url = jdbcUrl;
                } catch (Exception ignored) {
                    // If parsing fails, leave url as-is; JPA will likely fail and surface an error.
                }
            }

            // If user provided a JDBC url directly (jdbc:postgresql://...), optionally add sslmode
            if (url != null && url.startsWith("jdbc:postgresql://")) {
                if ((url.contains("render.com") || forceSsl) && !url.contains("sslmode=")) {
                    url = url + (url.contains("?") ? "&" : "?") + "sslmode=require";
                }
            }

            if (url != null && !url.isEmpty()) props.put("javax.persistence.jdbc.url", url);

            String user = System.getenv("JDBC_DATABASE_USERNAME");
            if (user == null) user = System.getenv("DATABASE_USERNAME");
            if (user == null) user = System.getenv("DB_USER");
            if (user == null) user = System.getenv("BACHHOA_DB_USER");
            if (user != null && !user.isEmpty()) props.put("javax.persistence.jdbc.user", user);

            String pass = System.getenv("JDBC_DATABASE_PASSWORD");
            if (pass == null) pass = System.getenv("DATABASE_PASSWORD");
            if (pass == null) pass = System.getenv("DB_PASSWORD");
            if (pass == null) pass = System.getenv("BACHHOA_DB_PASS");
            if (pass != null && !pass.isEmpty()) props.put("javax.persistence.jdbc.password", pass);

            String driver = System.getenv("JDBC_DATABASE_DRIVER");
            if (driver == null) driver = System.getenv("JDBC_DRIVER");
            if (driver != null && !driver.isEmpty()) props.put("javax.persistence.jdbc.driver", driver);

            // Optional Hibernate overrides
            String dialect = System.getenv("HIBERNATE_DIALECT");
            if (dialect != null && !dialect.isEmpty()) props.put("hibernate.dialect", dialect);

            String ddl = System.getenv("HIBERNATE_HBM2DDL_AUTO");
            if (ddl != null && !ddl.isEmpty()) props.put("hibernate.hbm2ddl.auto", ddl);

            // Create a Map<String,Object> copy because JPA expects Map<String,?>
            Map<String, Object> overrides = new HashMap<>(props);

            // Debug print of final URL/user (mask password)
            String debugUrl = (String) overrides.get("javax.persistence.jdbc.url");
            String debugUser = (String) overrides.get("javax.persistence.jdbc.user");
            if (debugUrl != null) System.err.println("JPAUtil: Using JDBC URL: " + debugUrl);
            if (debugUser != null) System.err.println("JPAUtil: Using DB user: " + debugUser);

            try {
                if (overrides.isEmpty()) {
                    return Persistence.createEntityManagerFactory(PERSISTENCE_UNIT_NAME);
                } else {
                    return Persistence.createEntityManagerFactory(PERSISTENCE_UNIT_NAME, overrides);
                }
            } catch (Throwable firstEx) {
                // If connection fails and it's postgres, try a fallback that disables cert validation (diagnostic)
                try {
                    String currentUrl = (String) overrides.get("javax.persistence.jdbc.url");
                    if (currentUrl != null && currentUrl.startsWith("jdbc:postgresql://") && !currentUrl.contains("sslfactory=")) {
                        String fallbackUrl = currentUrl + (currentUrl.contains("?") ? "&" : "?") + "sslfactory=org.postgresql.ssl.NonValidatingFactory";
                        System.err.println("EMF init failed, retrying with non-validating sslfactory: " + fallbackUrl);
                        overrides.put("javax.persistence.jdbc.url", fallbackUrl);
                        return Persistence.createEntityManagerFactory(PERSISTENCE_UNIT_NAME, overrides);
                    }
                } catch (Throwable e2) {
                    System.err.println("Fallback EMF init also failed: " + e2);
                }
                throw new RuntimeException(firstEx);
            }
        } catch (Throwable ex) {
            System.err.println("Lỗi khi khởi tạo EntityManagerFactory: " + ex);
            throw new RuntimeException(ex);
        }
    }

    public static EntityManager getEntityManager() {
        if (emf == null) {
            synchronized (JPAUtil.class) {
                if (emf == null) {
                    emf = buildEntityManagerFactory();
                }
            }
        }
        return emf.createEntityManager();
    }

    // Đóng EntityManagerFactory khi ứng dụng kết thúc (gọi từ context listener nếu cần)
    public static void close() {
        if (emf != null && emf.isOpen()) {
            emf.close();
        }
    }

}
