package com.example.booking.reservation.service;

import com.example.booking.reservation.TestcontainersConfiguration;
import com.example.booking.reservation.domain.Reservation;
import com.example.booking.reservation.domain.ReservationRepository;
import com.example.booking.reservation.domain.ReservationStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ReservationConfirmTest {

    @Autowired
    ReservationService reservationService;

    @Autowired
    ReservationRepository reservationRepository;

    @Autowired
    TransactionTemplate transactionTemplate;

    @MockitoBean
    KafkaTemplate<String, Object> kafkaTemplate;

    final List<Reservation> created = new ArrayList<>();

    @AfterEach
    void tearDown() {
        reservationRepository.deleteAll(created);
        created.clear();
    }

    @Test
    @DisplayName("결제가 완료되면 PENDING 예약이 CONFIRMED로 바뀐다")
    void confirm_pending_becomesConfirmed() {
        Reservation reservation = save(ReservationStatus.PENDING);

        reservationService.confirm(reservation.getId());

        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.CONFIRMED);
    }

    @Test
    @DisplayName("이미 취소된 예약은 결제 완료 이벤트가 늦게 도착해도 되살아나지 않는다")
    void confirm_cancelled_staysCancelled() {
        Reservation reservation = save(ReservationStatus.CANCELLED);

        reservationService.confirm(reservation.getId());

        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.CANCELLED);
    }

    @Test
    @DisplayName("취소가 커밋되기 직전에 결제 확정이 겹쳐도 취소 상태가 유지된다")
    void confirm_whileCancelInProgress_staysCancelled() throws Exception {
        Reservation reservation = save(ReservationStatus.PENDING);

        CompletableFuture<Void> confirming = transactionTemplate.execute(tx -> {
            Reservation target = reservationRepository.findById(reservation.getId()).orElseThrow();
            target.cancel();
            reservationRepository.flush();

            CompletableFuture<Void> future = CompletableFuture.runAsync(
                    () -> reservationService.confirm(reservation.getId()));
            sleep(500);

            return future;
        });
        confirming.get(10, TimeUnit.SECONDS);

        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.CANCELLED);
    }

    @Test
    @DisplayName("리마인더 처리 중에 취소된 예약이 CONFIRMED로 덮어써지지 않는다")
    void markReminderSent_cancelledMeanwhile_staysCancelled() {
        Reservation reservation = save(ReservationStatus.CONFIRMED);

        transactionTemplate.executeWithoutResult(tx -> {
            Reservation target = reservationRepository.findById(reservation.getId()).orElseThrow();
            CompletableFuture.runAsync(() -> reservationService.cancel(10L, reservation.getId())).join();
            target.markReminderSent();
        });

        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.CANCELLED);
    }

    private Reservation save(ReservationStatus status) {
        LocalDateTime startTime = LocalDateTime.now().plusDays(1);
        Reservation reservation = reservationRepository.save(Reservation.builder()
                .availableTimeId(1L)
                .userId(10L)
                .resourceId(1L)
                .resourceName("확정 테스트룸")
                .startTime(startTime)
                .endTime(startTime.plusHours(1))
                .status(status)
                .headCount(1)
                .amount(10000L)
                .build());
        created.add(reservation);

        return reservation;
    }

    private ReservationStatus statusOf(Reservation reservation) {
        return reservationRepository.findById(reservation.getId()).orElseThrow().getStatus();
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
