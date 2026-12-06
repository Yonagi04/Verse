package com.yonagi.verse;

import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@SpringBootConfiguration
@ConfigurationPropertiesScan
@EnableScheduling
@MapperScan(basePackages = "com.yonagi.verse", annotationClass = Mapper.class)
public class VerseApplication {

    public static void main(String[] args) {
        SpringApplication.run(VerseApplication.class, args);
    }
}
