package com.waker.storage.share;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.waker.common.error.ErrorCode;
import com.waker.common.error.WakerException;
import com.waker.storage.feedback.InMemoryRunFeedbackRepository;
import com.waker.storage.feedback.JdbcRunFeedbackRepository;
import com.waker.storage.feedback.RunFeedbackRecord;
import com.waker.storage.feedback.RunFeedbackRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class ShareAndFeedbackRepositoryTest {

    @Test
    void jdbcRepositoriesSupportFullShareAndFeedbackLifecycleOnH2PostgresMode() {
        String dbName = "waker_share_fb_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .load()
                .migrate();
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);

        verifyShareContract(new JdbcThreadShareRepository(jdbcTemplate));
        verifyFeedbackContract(new JdbcRunFeedbackRepository(jdbcTemplate));
    }

    @Test
    void inMemoryRepositoriesMatchJdbcContract() {
        verifyShareContract(new InMemoryThreadShareRepository());
        verifyFeedbackContract(new InMemoryRunFeedbackRepository());
    }

    private void verifyShareContract(ThreadShareRepository shareRepo) {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        ThreadShareRecord active = new ThreadShareRecord(
                "share-1",
                "tok-active",
                "thread-1",
                "user-1",
                "cp-1",
                3L,
                "{\"title\":\"Q4 Review\"}",
                "[]",
                now.plusSeconds(3600),
                null,
                now,
                now);
        ThreadShareRecord expired = new ThreadShareRecord(
                "share-2",
                "tok-expired",
                "thread-1",
                "user-1",
                null,
                1L,
                "{}",
                "[]",
                now.minusSeconds(10),
                null,
                now.minusSeconds(120),
                now.minusSeconds(120));

        shareRepo.create(active);
        shareRepo.create(expired);

        WakerException conflict = assertThrows(WakerException.class, () -> shareRepo.create(active));
        assertEquals(ErrorCode.CONFLICT.code(), conflict.code());

        assertEquals(1, shareRepo.countActive("thread-1", "user-1", now));
        assertEquals(2, shareRepo.listOwned("thread-1", "user-1").size());
        assertTrue(shareRepo.findActiveByToken("tok-active", now).isPresent());
        assertTrue(shareRepo.findActiveByToken("tok-expired", now).isEmpty());

        assertEquals(0, shareRepo.revoke("thread-1", "share-1", "other-user"));
        assertEquals(1, shareRepo.revoke("thread-1", "share-1", "user-1"));
        assertEquals(0, shareRepo.revoke("thread-1", "share-1", "user-1"));
        assertTrue(shareRepo.findActiveByToken("tok-active", now).isEmpty());
        assertEquals(0, shareRepo.countActive("thread-1", "user-1", now));
    }

    private void verifyFeedbackContract(RunFeedbackRepository feedbackRepo) {
        Instant now = Instant.parse("2026-12-11T10:00:00Z");
        RunFeedbackRecord fb1 =
                new RunFeedbackRecord("fb-1", "run-1", "thread-1", "user-1", "msg-1", 1, "Accurate summary", now, now);
        RunFeedbackRecord fb2 = new RunFeedbackRecord(
                "fb-2",
                "run-1",
                "thread-1",
                "user-2",
                "msg-1",
                -1,
                "Missing chart",
                now.plusSeconds(5),
                now.plusSeconds(5));

        feedbackRepo.create(fb1);
        feedbackRepo.create(fb2);

        WakerException conflict = assertThrows(WakerException.class, () -> feedbackRepo.create(fb1));
        assertEquals(ErrorCode.CONFLICT.code(), conflict.code());

        List<RunFeedbackRecord> list = feedbackRepo.listByThreadAndRun("thread-1", "run-1");
        assertEquals(2, list.size());
        assertEquals("fb-2", list.get(0).id());

        assertEquals(1, feedbackRepo.updateRatingAndComment("fb-1", -1, "Revised comment"));
        RunFeedbackRecord updated = feedbackRepo
                .findByThreadRunAndUser("thread-1", "run-1", "user-1")
                .orElseThrow();
        assertEquals(-1, updated.rating());
        assertEquals("Revised comment", updated.comment());

        assertEquals(0, feedbackRepo.deleteByIdAndUser("fb-1", "thread-1", "run-1", "other-user"));
        assertEquals(1, feedbackRepo.deleteByIdAndUser("fb-1", "thread-1", "run-1", "user-1"));
        assertEquals(1, feedbackRepo.deleteByThreadRunAndUser("thread-1", "run-1", "user-2"));
        assertTrue(feedbackRepo.listByThreadAndRun("thread-1", "run-1").isEmpty());
    }
}
