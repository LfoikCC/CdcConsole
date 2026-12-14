package com.cdcplatform;

import com.cdcplatform.config.SecretCipher;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication(exclude=org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration.class)
public class CdcPlatformApplication {
    public static void main(String[] args) {
        // 密钥不合法就别启动：否则应用起来了，但存量凭证一个都读不出，故障点会被推迟到第一次取数
        SecretCipher.initialize();
        SpringApplication.run(CdcPlatformApplication.class, args);
    }
}
