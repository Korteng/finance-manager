package ru.korteng.finance_manager.service;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import ru.korteng.finance_manager.event.TransactionEvent;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Публикация событий в Kafka, обёрнутая в circuit breaker + retry.
 * <p>
 * Вынесено отдельным бином намеренно: Resilience4j-аннотации построены на Spring AOP
 * (динамический прокси), который перехватывает только вызовы ИЗВНЕ бина. Self-invocation
 * (метод класса вызывает другой метод того же класса через {@code this.method()}) прокси
 * не проходит — аннотация на приватном/внутреннем методе просто не сработает.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TransactionEventPublisher {

    private static final String TOPIC = "transaction-events";
    private static final long SEND_TIMEOUT_SECONDS = 5;

    private final KafkaTemplate<String, TransactionEvent> kafkaTemplate;
    private final RabbitTemplate rabbitTemplate;

    @Value("${app-dead-letter.exchange}")
    private String deadLetterExchange;

    @Value("${app-dead-letter.process-routing-key}")
    private String processRoutingKey;

    @CircuitBreaker(name = "kafkaPublisher", fallbackMethod = "publishFallback")
    @Retry(name = "kafkaPublisher")
    public void publish(TransactionEvent event) {
        sendAndWait(event);
        log.info("Published {} event, eventId={}", event.getEventType(), event.getEventId());
    }

    /**
     * Для DeadLetterRetryConsumer: без circuit breaker, retry и fallback, при ошибке бросает
     * исключение. Если бы консьюмер звал publish(), fallback при недоступной Kafka сразу
     * возвращал бы событие в очередь process (без TTL и без счётчика попыток) - получился бы цикл.
     */
    public void publishDirect(TransactionEvent event) {
        sendAndWait(event);
        log.info("Published {} event from dead-letter retry, eventId={}", event.getEventType(), event.getEventId());
    }

    /**
     * KafkaTemplate.send() асинхронный: при недоступном брокере он не бросает исключение,
     * а возвращает упавший future. Без ожидания результата Resilience4j видит "успех",
     * и событие теряется молча. Поэтому ждём подтверждение от брокера с коротким таймаутом.
     */
    private void sendAndWait(TransactionEvent event) {
        try {
            kafkaTemplate.send(TOPIC, event.getEventId().toString(), event)
                    .get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing event", e);
        } catch (ExecutionException | TimeoutException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("Kafka publish failed: " + cause, e);
        }
    }

    /**
     * Срабатывает, когда все retry-попытки исчерпаны ИЛИ circuit breaker открыт (fail-fast,
     * без похода в Kafka вообще). Событие не теряется: уходит в RabbitMQ dead-letter
     * retry-цепочку (см. {@link ru.korteng.finance_manager.config.RabbitMQConfig}) -
     * TTL-based повторные попытки, после исчерпания лимита событие паркуется для
     * ручного разбора/replay. Это отдельный уровень надёжности от Resilience4j
     * (тот отвечает за быстрый локальный retry+circuit breaker, этот - за то, чтобы
     * событие вообще не потерялось, если тот уровень не справился).
     */
    private void publishFallback(TransactionEvent event, Throwable t) {
        log.error("Failed to publish {} event after retries/circuit open, eventId={}: {} - routing to dead-letter retry queue",
                event.getEventType(), event.getEventId(), t.getMessage(), t);
        rabbitTemplate.convertAndSend(deadLetterExchange, processRoutingKey, event);
    }
}
