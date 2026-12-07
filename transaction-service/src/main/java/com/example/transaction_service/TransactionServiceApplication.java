package com.example.transaction_service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

// net.example.transaction.api — сгенерированные контроллеры из OpenAPI, вне базового пакета.
@SpringBootApplication(scanBasePackages = {"com.example.transaction_service", "net.example.transaction.api"})
public class TransactionServiceApplication {

	public static void main(String[] args) {
		SpringApplication.run(TransactionServiceApplication.class, args);
	}

}
