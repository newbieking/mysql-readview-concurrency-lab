package com.newbieking.readviewlab;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class ReadViewLabApplication {

    public static void main(String[] args) {
        SpringApplication.run(ReadViewLabApplication.class, args);
    }

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(@Value("${app.redis.address}") String redisAddress) {
        Config config = new Config();
        config.useSingleServer()
                .setAddress(redisAddress)
                .setConnectionMinimumIdleSize(2)
                .setConnectionPoolSize(8);
        return Redisson.create(config);
    }
}
