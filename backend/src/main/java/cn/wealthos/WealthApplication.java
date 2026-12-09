package cn.wealthos;

import java.util.Arrays;
import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class WealthApplication {
    public static void main(String[] args) {
        if (Arrays.equals(args, new String[]{"migrate"})) {
            Flyway.configure()
                .dataSource(required("WEALTH_DB_URL"), "wealth_owner", required("WEALTH_OWNER_PASSWORD"))
                .cleanDisabled(true)
                .validateMigrationNaming(true)
                .load().migrate();
            return;
        }
        SpringApplication.run(WealthApplication.class, args);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required");
        }
        return value;
    }
}
