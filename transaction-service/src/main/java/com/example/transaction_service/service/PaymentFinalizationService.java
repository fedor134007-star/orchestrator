package com.example.transaction_service.service;

import com.example.transaction_service.messaging.PaymentResult;

/** Контракт идемпотентной финализации deposit/withdrawal. */
public interface PaymentFinalizationService {

    void finalize(PaymentResult result);
}
