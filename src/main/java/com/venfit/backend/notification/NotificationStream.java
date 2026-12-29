package com.venfit.backend.notification;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.notification.Notifications.Notification;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * U-032 알림 실시간 수신. 파드마다 DB에서 새 알림을 읽어 어느 파드에 연결돼도 빠지지 않는다. 연결하기 전의 알림은 보내지 않으며, 화면이 연결될 때마다 U-031로
 * 받는다. shortcut: 연결마다 3초에 한 번 조회한다, 동시 접속이 수백 명이면 파드마다 한 번에 모아 읽는다.
 */
@RestController
class NotificationStream {

    private static final Logger log = LoggerFactory.getLogger(NotificationStream.class);

    private static final Duration POLL = Duration.ofSeconds(3);

    private final Notifications notifications;
    private final Access access;
    private final JsonMapper json;
    private final Duration checkInterval;
    private volatile boolean stopping;

    NotificationStream(
            Notifications notifications,
            Access access,
            JsonMapper json,
            @Value("${venfit.notification.check-interval}") Duration checkInterval) {
        this.notifications = notifications;
        this.access = access;
        this.json = json;
        this.checkInterval = checkInterval;
    }

    /** 요청 스레드를 붙잡지 않게 연결마다 가상 스레드 하나가 쓴다. */
    @GetMapping("/api/v1/notifications/stream")
    void open(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String buyer = Notifications.buyer(access.currentUser());
        if (HttpMethod.HEAD.matches(request.getMethod())) {
            return; // 본문을 쓰지 않는 연결은 화면이 끊어도 알 수 없다
        }
        Supplier<CurrentUser> live = access.liveUser();
        // 응답을 열기 전에 읽어 두어, 이 뒤에 생긴 알림은 모두 이 연결로 보낸다
        Set<UUID> seen = ids(buyer);
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        response.flushBuffer();
        AsyncContext connection = request.startAsync();
        connection.setTimeout(0);
        Thread.ofVirtual()
                .name("notification-stream")
                .start(() -> {
                    try {
                        send(live, buyer, seen, connection.getResponse().getOutputStream());
                    } catch (IOException e) {
                        log.debug("화면이 알림 연결을 끊음");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (ApiException e) {
                        // 로그인이 끝났거나 확인하지 못했다. 화면이 다시 연결하면서 이유를 알게 된다
                        log.info("알림 연결을 끝냄 원인={}", e.code());
                    } catch (RuntimeException e) {
                        log.warn("알림 연결이 오류로 끝남 원인={}", e.getClass().getSimpleName());
                    } finally {
                        complete(connection);
                    }
                });
    }

    private static void complete(AsyncContext connection) {
        try {
            connection.complete();
        } catch (IllegalStateException e) {
            log.debug("화면이 끊겨 서버가 연결을 먼저 정리함");
        }
    }

    /** 서버를 끌 때 열린 연결을 기다리느라 종료가 늦어지지 않게 한다. */
    @EventListener(ContextClosedEvent.class)
    void stop() {
        stopping = true;
    }

    private void send(Supplier<CurrentUser> live, String buyer, Set<UUID> seen, OutputStream out)
            throws IOException, InterruptedException {
        long checked = System.nanoTime();
        while (!stopping) {
            Thread.sleep(POLL);
            var recent = notifications.recent(buyer);
            var before = seen;
            var fresh = recent.stream().filter(n -> !before.contains(n.notificationId())).toList();
            boolean due = System.nanoTime() - checked >= checkInterval.toNanos();
            if (fresh.isEmpty() && !due) {
                continue;
            }
            // 권한이 회수된 사람에게 가지 않게 보내기 직전에도 확인한다
            Notifications.buyer(live.get());
            checked = System.nanoTime();
            var text = new StringBuilder(fresh.isEmpty() ? ":\n\n" : "");
            for (Notification n : fresh) {
                text.append("id: ")
                        .append(n.notificationId())
                        .append("\nevent: ")
                        .append(n.kind())
                        .append("\ndata: ")
                        .append(json.writeValueAsString(n))
                        .append("\n\n");
            }
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            seen = recent.stream().map(Notification::notificationId).collect(Collectors.toSet());
        }
    }

    private Set<UUID> ids(String buyer) {
        return notifications.recent(buyer).stream()
                .map(Notification::notificationId)
                .collect(Collectors.toSet());
    }
}
