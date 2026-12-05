package jp.co.translacat;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** ガケイボの公開 API と独立したデータソースを起動する。 */
@EnableScheduling
@SpringBootApplication
public class AccountBookApplication {
    /** Spring Boot の構成を読み込んでサービスを起動する。 */
    public static void main(String[] args) {
        SpringApplication.run(AccountBookApplication.class, args);
    }
}
