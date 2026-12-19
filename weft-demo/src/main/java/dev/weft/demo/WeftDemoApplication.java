package dev.weft.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Demo application built on the weft Spring Boot starter. Everything weft-related
 * (engine beans, scheduling, web API, AOP tool instrumentation) comes from
 * auto-configuration; this class only enables component scanning for the demo's own
 * workflows, tools, and stand-in CRM/refund endpoints.
 */
@SpringBootApplication
public class WeftDemoApplication {

    public static void main(String[] args) {
        SpringApplication.run(WeftDemoApplication.class, args);
    }
}
