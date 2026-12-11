package com.waker.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class WakerApplication {

    public static void main(String[] args) {
        SpringApplication.run(WakerApplication.class, args);
    }
}
