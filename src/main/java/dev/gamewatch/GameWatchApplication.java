package dev.gamewatch;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class GameWatchApplication {
    public static void main(String[] args) {
        SpringApplication.run(GameWatchApplication.class, args);
    }
}
