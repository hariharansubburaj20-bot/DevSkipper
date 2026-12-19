package example;

import org.apache.kafka.clients.admin.Admin;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@SpringBootApplication
public class TradeService {
    public static void main(String[] args) { SpringApplication.run(TradeService.class, args); }

    @Bean(destroyMethod = "close")
    Admin broker(@Value("${broker}") String address) {
        return Admin.create(Map.of("bootstrap.servers", address));
    }

    @Bean
    HealthIndicator kafkaHealth(Admin broker) {
        return () -> {
            try {
                broker.describeCluster().clusterId().get(2, TimeUnit.SECONDS);
                return Health.up().build();
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                return Health.down().build();
            }
        };
    }

}

@RestController
record Overview(JdbcTemplate database, Admin broker) {
    @GetMapping("/")
    Map<String,Object> overview() throws Exception {
        return Map.of("service", "trade-service",
                "database", database.queryForObject("select current_database()", String.class),
                "brokers", broker.describeCluster().nodes().get(3, TimeUnit.SECONDS).size());
    }
}
