package cn.opsbridge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;

@SpringBootApplication
@EnableMethodSecurity
@org.springframework.scheduling.annotation.EnableScheduling
public class OpsBridgeApplication {
    public static void main(String[] args) {
        SpringApplication.run(OpsBridgeApplication.class, args);
    }
}
