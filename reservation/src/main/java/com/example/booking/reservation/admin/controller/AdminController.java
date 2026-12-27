package com.example.booking.reservation.admin.controller;

import com.example.booking.core.auth.AuthPrincipal;
import com.example.booking.reservation.admin.dto.AdminReservationResponse;
import com.example.booking.reservation.dto.CalendarReservationResponse;
import com.example.booking.reservation.service.ReservationService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class AdminController {

    private final ReservationService reservationService;

    @GetMapping("/api/v1/admin/reservations/calendar")
    public Map<LocalDate, List<CalendarReservationResponse>> getCalendar(
            @AuthenticationPrincipal AuthPrincipal principal,
            @RequestParam int year,
            @RequestParam int month) {
        return reservationService.getCalendar(principal.userId(), year, month);
    }

    @PutMapping("/api/v1/admin/reservations/{reservationId}/confirm")
    public AdminReservationResponse confirm(@AuthenticationPrincipal AuthPrincipal principal,
                                            @PathVariable Long reservationId) {
        return reservationService.adminConfirm(principal.userId(), reservationId);
    }

    @PutMapping("/api/v1/admin/reservations/{reservationId}/cancel")
    public AdminReservationResponse cancel(@AuthenticationPrincipal AuthPrincipal principal,
                                           @PathVariable Long reservationId) {
        return reservationService.adminCancel(principal.userId(), reservationId);
    }

}