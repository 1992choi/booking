package com.example.booking.reservation.service;

import com.example.booking.core.audit.AuditService;
import com.example.booking.core.error.BusinessException;
import com.example.booking.core.error.CommonErrorCode;
import com.example.booking.reservation.domain.Reservation;
import com.example.booking.reservation.domain.ReservationRepository;
import com.example.booking.reservation.domain.ReservationStatus;
import com.example.booking.reservation.dto.CalendarReservationResponse;
import com.example.booking.reservation.dto.CreateReservationRequest;
import com.example.booking.reservation.dto.PageResponse;
import com.example.booking.reservation.dto.ReservationResponse;
import com.example.booking.reservation.error.ReservationErrorCode;
import com.example.booking.reservation.event.ReservationCancelledDomainEvent;
import com.example.booking.reservation.event.ReservationCreatedDomainEvent;
import com.example.booking.reservation.event.ReservationReminderDomainEvent;
import com.example.booking.reservation.admin.dto.AdminReservationResponse;
import com.example.booking.reservation.merchant.domain.Merchant;
import com.example.booking.reservation.merchant.domain.MerchantRepository;
import com.example.booking.reservation.resource.domain.AvailableTime;
import com.example.booking.reservation.resource.domain.AvailableTimeRepository;
import com.example.booking.reservation.resource.domain.AvailableTimeStatus;
import com.example.booking.reservation.resource.domain.Resource;
import com.example.booking.reservation.resource.domain.ResourceRepository;
import com.example.booking.reservation.user.domain.UserSync;
import com.example.booking.reservation.user.domain.UserSyncRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReservationService {

    private static final String LOCK_PREFIX = "reservation:lock:";
    private static final String IDEMPOTENCY_CACHE = "reservation-idempotency";

    private final ReservationRepository reservationRepository;
    private final ResourceRepository resourceRepository;
    private final AvailableTimeRepository availableTimeRepository;
    private final UserSyncRepository userSyncRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final MerchantRepository merchantRepository;
    private final RedissonClient redissonClient;
    private final AuditService auditService;
    private final CacheManager cacheManager;

    @Transactional
    public List<ReservationResponse> create(Long userId, CreateReservationRequest request, String idempotencyKey) {
        Cache idempotencyCache = idempotencyKey == null ? null : cacheManager.getCache(IDEMPOTENCY_CACHE);
        String idempotencyCacheKey = userId + ":" + idempotencyKey;

        if (idempotencyCache != null) {
            Cache.ValueWrapper wrapper = idempotencyCache.get(idempotencyCacheKey);
            if (wrapper != null) {
                log.info("멱등 응답 반환 userId={}, idempotencyKey={}", userId, idempotencyKey);

                @SuppressWarnings("unchecked")
                List<ReservationResponse> cached = (List<ReservationResponse>) wrapper.get();

                return cached;
            }
        }

        RLock lock = redissonClient.getLock(LOCK_PREFIX + request.resourceId());

        boolean acquired;
        try {
            acquired = lock.tryLock(3, 5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ReservationErrorCode.LOCK_FAILED);
        }

        if (!acquired) {
            throw new BusinessException(ReservationErrorCode.LOCK_FAILED);
        }

        try {
            Resource resource = resourceRepository.findById(request.resourceId())
                    .orElseThrow(() -> new BusinessException(ReservationErrorCode.RESOURCE_NOT_FOUND));

            if (request.headCount() > resource.getMaxCapacity()) {
                throw new BusinessException(ReservationErrorCode.CAPACITY_EXCEEDED);
            }

            List<AvailableTime> slots = availableTimeRepository.findAllById(request.availableTimeIds());
            validateSlots(slots, request.resourceId(), request.headCount(), resource.getMaxCapacity());

            List<Reservation> reservations = buildReservations(slots, userId, resource, request.headCount());
            reservationRepository.saveAll(reservations);

            reservations.forEach(reservation ->
                    eventPublisher.publishEvent(new ReservationCreatedDomainEvent(
                            reservation.getId(), userId, request.resourceId(), resource.getPrice(),
                            reservation.getAvailableTimeId())));
            log.info("예약 생성 userId={}, resourceId={}, slotCount={}", userId, request.resourceId(), reservations.size());
            auditService.record("RESERVATION_CREATED", userId, Map.of(
                    "resourceId", request.resourceId(),
                    "reservationIds", reservations.stream().map(Reservation::getId).toList()));

            List<ReservationResponse> response = reservations.stream().map(ReservationResponse::from).toList();
            if (idempotencyCache != null) {
                idempotencyCache.put(idempotencyCacheKey, new ArrayList<>(response));
            }

            return response;
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private void validateSlots(List<AvailableTime> slots, Long resourceId, int headCount, int maxCapacity) {
        for (AvailableTime slot : slots) {
            if (!slot.getResourceId().equals(resourceId)) {
                throw new BusinessException(ReservationErrorCode.CONFLICT);
            }
            if (slot.getStatus() == AvailableTimeStatus.BLOCKED) {
                throw new BusinessException(ReservationErrorCode.CONFLICT);
            }
            int occupied = reservationRepository.findOverlapping(resourceId, slot.getStartTime(), slot.getEndTime())
                    .stream().mapToInt(Reservation::getHeadCount).sum();
            if (occupied + headCount > maxCapacity) {
                throw new BusinessException(ReservationErrorCode.CONFLICT);
            }
        }
    }

    private List<Reservation> buildReservations(List<AvailableTime> slots, Long userId, Resource resource, int headCount) {
        return slots.stream()
                .map(slot -> Reservation.builder()
                        .availableTimeId(slot.getId())
                        .userId(userId)
                        .resourceId(resource.getId())
                        .resourceName(resource.getName())
                        .startTime(slot.getStartTime())
                        .endTime(slot.getEndTime())
                        .status(ReservationStatus.PENDING)
                        .headCount(headCount)
                        .amount(resource.getPrice())
                        .build())
                .toList();
    }

    @Transactional(readOnly = true)
    public ReservationResponse getById(Long userId, Long reservationId) {
        Reservation reservation = findOrThrow(reservationId);
        if (!reservation.getUserId().equals(userId)) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }

        return ReservationResponse.from(reservation);
    }

    @Transactional(readOnly = true)
    public PageResponse<ReservationResponse> getMyReservations(Long userId, ReservationStatus status, Pageable pageable) {
        return PageResponse.from(
                reservationRepository.findByUser(userId, status, pageable)
                        .map(ReservationResponse::from)
        );
    }

    @Transactional
    public ReservationResponse cancel(Long userId, Long reservationId) {
        Reservation reservation = findOrThrow(reservationId);

        if (!reservation.getUserId().equals(userId)) {
            throw new BusinessException(ReservationErrorCode.NOT_MY_RESERVATION);
        }

        reservation.cancel();
        eventPublisher.publishEvent(new ReservationCancelledDomainEvent(
                reservationId, userId, reservation.getAvailableTimeId()));
        log.info("예약 취소 reservationId={}, userId={}", reservationId, userId);
        auditService.record("RESERVATION_CANCELLED", userId, Map.of("reservationId", reservationId));

        return ReservationResponse.from(reservation);
    }

    @Transactional(readOnly = true)
    public Map<LocalDate, List<CalendarReservationResponse>> getCalendar(Long userId, int year, int month) {
        List<Long> merchantIds = merchantRepository.findAllByUserId(userId).stream()
                .map(Merchant::getId).toList();
        List<Long> resourceIds = resourceRepository.findAllByMerchantIdIn(merchantIds).stream()
                .map(Resource::getId).toList();

        if (resourceIds.isEmpty()) {
            return new TreeMap<>();
        }

        LocalDateTime from = LocalDate.of(year, month, 1).atStartOfDay();
        LocalDateTime to = from.plusMonths(1);

        return reservationRepository.findByMonthRange(resourceIds, from, to).stream()
                .collect(Collectors.groupingBy(
                        r -> r.getStartTime().toLocalDate(),
                        TreeMap::new,
                        Collectors.mapping(CalendarReservationResponse::from, Collectors.toList())
                ));
    }

    @Transactional
    public void confirm(Long reservationId) {
        Reservation reservation = findForUpdateOrThrow(reservationId);
        if (reservation.isCancelled()) {
            log.warn("취소된 예약의 결제 완료 수신 — 확정하지 않음, 환불 필요 reservationId={}", reservationId);
            return;
        }

        reservation.confirm();
    }

    @Transactional
    public AdminReservationResponse adminConfirm(Long userId, Long reservationId) {
        Reservation reservation = findForUpdateOrThrow(reservationId);
        validateMerchantAccess(userId, reservation);
        if (reservation.isCancelled()) {
            throw new BusinessException(ReservationErrorCode.ALREADY_CANCELLED);
        }

        reservation.confirm();

        return toAdminResponse(ReservationResponse.from(reservation));
    }

    @Transactional
    public AdminReservationResponse adminCancel(Long userId, Long reservationId) {
        Reservation reservation = findOrThrow(reservationId);
        validateMerchantAccess(userId, reservation);

        reservation.cancel();
        eventPublisher.publishEvent(new ReservationCancelledDomainEvent(
                reservationId, reservation.getUserId(), reservation.getAvailableTimeId()));
        return toAdminResponse(ReservationResponse.from(reservation));
    }

    private AdminReservationResponse toAdminResponse(ReservationResponse r) {
        String userName = userSyncRepository.findById(r.userId())
                .map(UserSync::getName).orElse(null);
        return new AdminReservationResponse(
                r.id(), r.status().name(), r.resourceName(),
                r.startTime(), r.endTime(), r.headCount(), r.amount(), r.userId(), userName);
    }

    @Transactional(readOnly = true)
    public PageResponse<ReservationResponse> getByResourceIds(List<Long> resourceIds, ReservationStatus status, Pageable pageable) {
        return PageResponse.from(
                reservationRepository.findByResources(resourceIds, status, pageable)
                        .map(ReservationResponse::from)
        );
    }

    @Transactional
    public void cancelByPaymentFailure(Long reservationId) {
        reservationRepository.findById(reservationId).ifPresent(reservation -> {
            reservation.cancel();
            eventPublisher.publishEvent(new ReservationCancelledDomainEvent(
                    reservationId, reservation.getUserId(), reservation.getAvailableTimeId()));
            log.warn("결제 실패로 예약 취소 reservationId={}, userId={}", reservationId, reservation.getUserId());
        });
    }

    @Transactional
    public void sendReminders(int windowMinutes) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime to = now.plusMinutes(windowMinutes);

        List<Reservation> targets = reservationRepository.findReminderTargets(now, to);
        targets.forEach(reservation -> {
            reservation.markReminderSent();
            eventPublisher.publishEvent(new ReservationReminderDomainEvent(reservation.getId(), reservation.getUserId()));
        });
        log.info("예약 리마인더 대상 처리 count={}", targets.size());
    }

    private void validateMerchantAccess(Long userId, Reservation reservation) {
        Resource resource = resourceRepository.findById(reservation.getResourceId())
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.RESOURCE_NOT_FOUND));
        boolean hasMerchantAccess = merchantRepository.findAllByUserId(userId).stream()
                .anyMatch(m -> m.getId().equals(resource.getMerchantId()));
        if (!hasMerchantAccess) {
            throw new BusinessException(CommonErrorCode.FORBIDDEN);
        }
    }

    // 확정은 취소·만료와 겹칠 수 있어 행 락을 잡고 최신 상태를 읽는다.
    private Reservation findForUpdateOrThrow(Long reservationId) {
        return reservationRepository.findByIdForUpdate(reservationId)
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.NOT_FOUND));
    }

    private Reservation findOrThrow(Long reservationId) {
        return reservationRepository.findById(reservationId)
                .orElseThrow(() -> new BusinessException(ReservationErrorCode.NOT_FOUND));
    }

}
