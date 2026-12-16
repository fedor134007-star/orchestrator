package com.example.transaction_service.config;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.ToStringSerializer;

import java.math.BigDecimal;

/**
 * Денежные суммы наружу отдаются строками ("100.00"), чтобы клиент не терял
 * точность на числах с плавающей точкой. Запросы принимают и число, и строку.
 */
@Configuration
public class JacksonConfig {

    @Bean
    JsonMapperBuilderCustomizer bigDecimalAsString() {
        return builder -> builder.addModule(new SimpleModule()
                .addSerializer(BigDecimal.class, ToStringSerializer.instance));
    }
}
