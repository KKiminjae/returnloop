package returnloop.refund.pg;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import returnloop.ReturnloopApplication;
import returnloop.payment.domain.Payment;
import returnloop.payment.domain.PaymentRepository;
import returnloop.refund.domain.RefundJobRepository;
import returnloop.refund.dto.RefundResult;
import returnloop.refund.pg.RefundGateway.QueryResult;
import returnloop.refund.pg.RefundLedger.LedgerResult;
import returnloop.refund.reconciliation.RefundReconciliationService;
import returnloop.refund.reconciliation.RefundReconciliationTransactionService;
import returnloop.refund.service.RefundService;
import returnloop.refund.worker.RefundWorker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
@Testcontainers
class RefundReconciliationIntegrationTests {

	@Container
	@ServiceConnection
	static MySQLContainer mysql = new MySQLContainer("mysql:8.4");

	private static final Instant START = Instant.parse("2026-11-26T00:00:00Z");

	@Autowired
	PaymentRepository payments;

	@Autowired
	RefundService refunds;

	@Autowired
	RefundJobRepository jobs;

	@Autowired
	RefundReconciliationTransactionService transactions;

	@Autowired
	JdbcTemplate jdbc;

	@AfterEach
	void 환불_데이터를_정리한다() {
		jdbc.update("DELETE FROM refund_reconciliation_issue");
		jdbc.update("DELETE FROM refund_attempt");
		jdbc.update("DELETE FROM refund_job");
		jdbc.update("DELETE FROM refund");
		jdbc.update("DELETE FROM payment");
	}

	@Test
	void 한_번의_대사에서_45건을_조회하고_마지막_페이지의_환불까지_복구한다() throws Exception {
		try (MockPgServer server = new MockPgServer()) {
			HttpRefundGateway gateway = new HttpRefundGateway(server.주소(), Duration.ofSeconds(2));
			for (int index = 0; index < 45; index++) {
				RefundTarget target = 환불을_준비한다("UNKNOWN", "NEEDS_REVIEW", "PAID");
				gateway.refund(target.paymentId(), 15000, target.key());
			}
			RefundTarget pending = 환불을_준비한다("PENDING", "PENDING", "PAID");

			대사를_실행한다(gateway, START);

			assertEquals(45, server.조회_횟수());
			assertEquals(45, server.환불_요청_횟수());
			assertEquals(45, jdbc.queryForObject("""
					SELECT COUNT(DISTINCT r.id) FROM refund r JOIN payment p ON p.id = r.payment_id
					JOIN refund_job j ON j.refund_id = r.id JOIN refund_attempt a ON a.refund_id = r.id
					WHERE r.status = 'SUCCEEDED' AND p.status = 'REFUNDED' AND j.status = 'COMPLETED'
					  AND j.query_count = 3 AND a.operation = 'RECONCILE' AND a.outcome = 'SUCCEEDED'
					""", Integer.class));
			assertEquals(45, jdbc.queryForObject("SELECT COUNT(*) FROM refund_attempt", Integer.class));

			대사를_실행한다(gateway, START.plusSeconds(60));

			assertEquals(90, server.조회_횟수());
			assertEquals(45, server.환불_요청_횟수());
			assertEquals(45, jdbc.queryForObject("SELECT COUNT(*) FROM refund_attempt", Integer.class));
			assertEquals(1, jdbc.queryForObject("""
					SELECT COUNT(*) FROM refund r JOIN payment p ON p.id = r.payment_id
					JOIN refund_job j ON j.refund_id = r.id
					WHERE r.id = ? AND r.status = 'PENDING' AND p.status = 'PAID' AND j.status = 'PENDING'
					""", Integer.class, pending.refundId()));
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM refund_reconciliation_issue", Integer.class));
		}
	}

	@Test
	void 일치하는_PG_최종_실패를_확정하고_재요청에는_기존_환불을_반환한다() throws Exception {
		try (MockPgServer server = new MockPgServer()) {
			HttpRefundGateway gateway = new HttpRefundGateway(server.주소(), Duration.ofSeconds(2));
			RefundTarget target = 환불을_준비한다("UNKNOWN", "NEEDS_REVIEW", "PAID");
			RefundTarget mismatch = 환불을_준비한다("UNKNOWN", "NEEDS_REVIEW", "PAID");
			server.환불_실패를_기록한다(target.paymentId(), 15000, target.key());
			server.환불_실패를_기록한다(mismatch.paymentId(), 10000, mismatch.key());

			대사를_실행한다(gateway, START);
			대사를_실행한다(gateway, START.plusSeconds(60));

			RefundResult repeated = refunds.createRefund(target.paymentId());
			assertEquals(target.refundId(), repeated.id());
			assertEquals(4, server.조회_횟수());
			assertEquals(0, server.환불_요청_횟수());
			assertEquals(1, jdbc.queryForObject("""
					SELECT COUNT(*) FROM refund r JOIN payment p ON p.id = r.payment_id
					JOIN refund_job j ON j.refund_id = r.id JOIN refund_attempt a ON a.refund_id = r.id
					WHERE r.id = ? AND r.status = 'FAILED' AND p.status = 'PAID' AND j.status = 'COMPLETED'
					  AND j.query_count = 3 AND a.operation = 'RECONCILE' AND a.outcome = 'FAILED'
					""", Integer.class, target.refundId()));
			assertEquals(1, jdbc.queryForObject(
					"SELECT COUNT(*) FROM refund_attempt WHERE refund_id = ?", Integer.class, target.refundId()));
			assertEquals(1, jdbc.queryForObject("""
					SELECT COUNT(*) FROM refund r JOIN payment p ON p.id = r.payment_id
					JOIN refund_job j ON j.refund_id = r.id
					JOIN refund_reconciliation_issue i ON i.refund_id = r.id
					WHERE r.id = ? AND r.status = 'UNKNOWN' AND p.status = 'PAID' AND j.status = 'NEEDS_REVIEW'
					  AND j.query_count = 3 AND i.mismatch_type = 'AMOUNT_MISMATCH'
					""", Integer.class, mismatch.refundId()));
			assertEquals(0, jdbc.queryForObject(
					"SELECT COUNT(*) FROM refund_attempt WHERE refund_id = ?", Integer.class, mismatch.refundId()));
			assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM refund_reconciliation_issue", Integer.class));
		}
	}

	@Test
	void 확정_상태와_금액_충돌을_기록하고_반복_탐지는_같은_행을_갱신한다() throws Exception {
		try (MockPgServer server = new MockPgServer()) {
			HttpRefundGateway gateway = new HttpRefundGateway(server.주소(), Duration.ofSeconds(2));
			RefundTarget target = 환불을_준비한다("FAILED", "COMPLETED", "PAID");
			gateway.refund(target.paymentId(), 10000, target.key());

			Instant repeatedAt = START.plusSeconds(60);
			대사를_실행한다(gateway, START);
			대사를_실행한다(gateway, repeatedAt);

			assertEquals(2, server.조회_횟수());
			assertEquals("FAILED", jdbc.queryForObject(
					"SELECT status FROM refund WHERE id = ?", String.class, target.refundId()));
			assertEquals("PAID", jdbc.queryForObject(
					"SELECT status FROM payment WHERE id = ?", String.class, target.paymentId()));
			assertEquals("COMPLETED", jdbc.queryForObject(
					"SELECT status FROM refund_job WHERE refund_id = ?", String.class, target.refundId()));
			assertEquals(3, jdbc.queryForObject(
					"SELECT query_count FROM refund_job WHERE refund_id = ?", Integer.class, target.refundId()));
			assertEquals(0, jdbc.queryForObject(
					"SELECT COUNT(*) FROM refund_attempt WHERE refund_id = ?", Integer.class, target.refundId()));
			assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM refund_reconciliation_issue", Integer.class));
			assertEquals(2, jdbc.queryForObject("""
					SELECT COUNT(*) FROM refund_reconciliation_issue WHERE refund_id = ?
					  AND internal_amount = 15000 AND pg_amount = 10000
					  AND mismatch_type IN ('AMOUNT_MISMATCH', 'STATUS_CONFLICT')
					""", Integer.class, target.refundId()));
			LocalDateTime firstDetectedAt = LocalDateTime.ofInstant(START, ZoneOffset.UTC);
			LocalDateTime lastDetectedAt = LocalDateTime.ofInstant(repeatedAt, ZoneOffset.UTC);
			assertEquals(List.of(firstDetectedAt, firstDetectedAt), jdbc.queryForList("""
					SELECT first_detected_at FROM refund_reconciliation_issue WHERE refund_id = ?
					""", LocalDateTime.class, target.refundId()));
			assertEquals(List.of(lastDetectedAt, lastDetectedAt), jdbc.queryForList("""
					SELECT last_detected_at FROM refund_reconciliation_issue WHERE refund_id = ?
					""", LocalDateTime.class, target.refundId()));
			assertEquals(1, server.환불_요청_횟수());
		}
	}

	@Test
	void PG_거래가_없을_때_내부_성공_건만_조사_기록을_남긴다() throws Exception {
		try (MockPgServer server = new MockPgServer()) {
			HttpRefundGateway gateway = new HttpRefundGateway(server.주소(), Duration.ofSeconds(2));
			RefundTarget succeeded = 환불을_준비한다("SUCCEEDED", "COMPLETED", "REFUNDED");
			RefundTarget unknown = 환불을_준비한다("UNKNOWN", "NEEDS_REVIEW", "PAID");
			RefundTarget failed = 환불을_준비한다("FAILED", "COMPLETED", "PAID");

			대사를_실행한다(gateway, START);
			대사를_실행한다(gateway, START.plusSeconds(60));

			assertEquals(6, server.조회_횟수());
			assertEquals(0, server.환불_요청_횟수());
			assertEquals(succeeded.refundId(), jdbc.queryForObject("""
					SELECT refund_id FROM refund_reconciliation_issue WHERE mismatch_type = 'MISSING_PG_RECORD'
					  AND TIMESTAMPDIFF(SECOND, first_detected_at, last_detected_at) = 60
					""", Long.class));
			assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM refund_reconciliation_issue", Integer.class));
			assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM refund_attempt", Integer.class));
			assertEquals(1, jdbc.queryForObject("""
					SELECT COUNT(*) FROM refund r JOIN payment p ON p.id = r.payment_id
					JOIN refund_job j ON j.refund_id = r.id
					WHERE r.id = ? AND r.status = 'SUCCEEDED' AND p.status = 'REFUNDED' AND j.status = 'COMPLETED'
					  AND j.query_count = 3
					""", Integer.class, succeeded.refundId()));
			assertEquals(1, jdbc.queryForObject("""
					SELECT COUNT(*) FROM refund r JOIN payment p ON p.id = r.payment_id
					JOIN refund_job j ON j.refund_id = r.id
					WHERE r.id = ? AND r.status = 'UNKNOWN' AND p.status = 'PAID' AND j.status = 'NEEDS_REVIEW'
					  AND j.query_count = 3
					""", Integer.class, unknown.refundId()));
			assertEquals(1, jdbc.queryForObject("""
					SELECT COUNT(*) FROM refund r JOIN payment p ON p.id = r.payment_id
					JOIN refund_job j ON j.refund_id = r.id
					WHERE r.id = ? AND r.status = 'FAILED' AND p.status = 'PAID' AND j.status = 'COMPLETED'
					  AND j.query_count = 3
					""", Integer.class, failed.refundId()));
		}
	}

	@Test
	void 작업_완료_갱신이_거부되면_환불과_결제와_대사_이력이_함께_롤백된다() throws Exception {
		try (MockPgServer server = new MockPgServer()) {
			HttpRefundGateway gateway = new HttpRefundGateway(server.주소(), Duration.ofSeconds(2));
			RefundTarget target = 환불을_준비한다("UNKNOWN", "NEEDS_REVIEW", "PAID");
			gateway.refund(target.paymentId(), 15000, target.key());
			jdbc.execute("ALTER TABLE refund_job ADD CONSTRAINT ck_test_reject_reconciliation CHECK (status <> 'COMPLETED')");
			try {
				long jobId = jdbc.queryForObject(
						"SELECT id FROM refund_job WHERE refund_id = ?", Long.class, target.refundId());
				LedgerResult record = gateway.queryLedger(target.key());
				assertEquals(QueryResult.SUCCEEDED, record.status());
				assertThrows(DataIntegrityViolationException.class,
						() -> transactions.apply(jobId, record, START));
				assertEquals("UNKNOWN", jdbc.queryForObject(
						"SELECT status FROM refund WHERE id = ?", String.class, target.refundId()));
				assertEquals("PAID", jdbc.queryForObject(
						"SELECT status FROM payment WHERE id = ?", String.class, target.paymentId()));
				assertEquals("NEEDS_REVIEW", jdbc.queryForObject(
						"SELECT status FROM refund_job WHERE id = ?", String.class, jobId));
				assertEquals(3, jdbc.queryForObject(
						"SELECT query_count FROM refund_job WHERE id = ?", Integer.class, jobId));
				assertEquals(0, jdbc.queryForObject(
						"SELECT COUNT(*) FROM refund_attempt WHERE refund_id = ?", Integer.class, target.refundId()));
				assertEquals(QueryResult.SUCCEEDED, gateway.queryLedger(target.key()).status());
			} finally {
				jdbc.execute("ALTER TABLE refund_job DROP CHECK ck_test_reject_reconciliation");
			}
		}
	}

	@Test
	void Worker를_끄고_대사만_켜도_스케줄러가_복구한다() throws Exception {
		try (MockPgServer server = new MockPgServer()) {
			HttpRefundGateway gateway = new HttpRefundGateway(server.주소(), Duration.ofSeconds(2));
			RefundTarget target = 환불을_준비한다("UNKNOWN", "NEEDS_REVIEW", "PAID");
			gateway.refund(target.paymentId(), 15000, target.key());

			try (ConfigurableApplicationContext app = new SpringApplicationBuilder(ReturnloopApplication.class)
					.web(WebApplicationType.NONE)
					.run("--spring.datasource.url=" + mysql.getJdbcUrl(),
							"--spring.datasource.username=" + mysql.getUsername(),
							"--spring.datasource.password=" + mysql.getPassword(),
							"--returnloop.refund.worker.enabled=false",
							"--returnloop.refund.worker.pg-base-url=" + server.주소(),
							"--returnloop.refund.reconciliation.enabled=true")) {
				assertEquals(0, app.getBeansOfType(RefundWorker.class).size());
				Set<ScheduledTask> scheduledTasks = app.getBean(ScheduledTaskHolder.class).getScheduledTasks();
				assertEquals(1, scheduledTasks.size());
				FixedDelayTask reconciliationTask = assertInstanceOf(FixedDelayTask.class,
						scheduledTasks.iterator().next().getTask());
				assertEquals(Duration.ofMinutes(5), reconciliationTask.getIntervalDuration());
				long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
				String status;
				do {
					status = jdbc.queryForObject("SELECT status FROM refund WHERE id = ?", String.class, target.refundId());
					if (!"SUCCEEDED".equals(status)) {
						Thread.sleep(50);
					}
				} while (!"SUCCEEDED".equals(status) && System.nanoTime() < deadline);
				assertEquals("SUCCEEDED", status);
				assertEquals(1, server.조회_횟수());
				assertEquals(1, server.환불_요청_횟수());
				assertEquals(1, jdbc.queryForObject("""
						SELECT COUNT(*) FROM refund r
						JOIN payment p ON p.id = r.payment_id
						JOIN refund_job j ON j.refund_id = r.id
						WHERE r.id = ?
						  AND r.status = 'SUCCEEDED'
						  AND p.status = 'REFUNDED'
						  AND j.status = 'COMPLETED'
						  AND j.query_count = 3
						""", Integer.class, target.refundId()));
				assertEquals(1, jdbc.queryForObject("""
						SELECT COUNT(*) FROM refund_attempt
						WHERE refund_id = ?
						  AND operation = 'RECONCILE'
						  AND outcome = 'SUCCEEDED'
						""", Integer.class, target.refundId()));

				assertEquals(1, jdbc.queryForObject(
						"SELECT COUNT(*) FROM refund_attempt",
						Integer.class));

				assertEquals(0, jdbc.queryForObject(
						"SELECT COUNT(*) FROM refund_reconciliation_issue",
						Integer.class));
			}
		}
	}

	private RefundTarget 환불을_준비한다(String refundStatus, String jobStatus, String paymentStatus) {
		long paymentId = payments.saveAndFlush(new Payment(15000L)).getId();
		long refundId = refunds.createRefund(paymentId).id();
		String key = jdbc.queryForObject("SELECT idempotency_key FROM refund WHERE id = ?", String.class, refundId);
		jdbc.update("UPDATE payment SET status = ? WHERE id = ?", paymentStatus, paymentId);
		jdbc.update("UPDATE refund SET status = ? WHERE id = ?", refundStatus, refundId);
		if (!"PENDING".equals(jobStatus)) {
			jdbc.update("""
					UPDATE refund_job SET status = ?, operation = 'QUERY_PG', query_count = 3 WHERE refund_id = ?
					""", jobStatus, refundId);
		}
		return new RefundTarget(paymentId, refundId, key);
	}

	private void 대사를_실행한다(HttpRefundGateway gateway, Instant observedAt) {
		new RefundReconciliationService(jobs, gateway, transactions, Clock.fixed(observedAt, ZoneOffset.UTC)).reconcile();
	}

	private record RefundTarget(long paymentId, long refundId, String key) {
	}
}
