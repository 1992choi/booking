package com.example.booking.payment.adapter.in.web;

import com.example.booking.core.auth.AuthPrincipal;
import com.example.booking.payment.application.port.in.GetPaymentUseCase;
import com.example.booking.payment.application.port.in.PaymentResponse;
import com.example.booking.payment.application.port.in.RefundPaymentUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class PaymentController {

    private final GetPaymentUseCase getPaymentUseCase;
    private final RefundPaymentUseCase refundPaymentUseCase;

    @GetMapping("/api/v1/payments/{reservationId}")
    public PaymentResponse getByReservationId(@AuthenticationPrincipal AuthPrincipal principal,
                                              @PathVariable Long reservationId) {
        return getPaymentUseCase.getByReservationId(principal.userId(), reservationId);
    }

    @PostMapping("/api/v1/payments/{reservationId}/refund")
    public PaymentResponse refund(@AuthenticationPrincipal AuthPrincipal principal,
                                  @PathVariable Long reservationId) {
        return refundPaymentUseCase.refund(principal.userId(), reservationId);
    }

}
