package org.grit.daynomy.league.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.persistence.EntityManager;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.grit.daynomy.league.domain.LeagueTypes.LeagueType;
import org.grit.daynomy.league.domain.WeeklyLeaderboard;
import org.grit.daynomy.league.repository.WeeklyLeaderboardRepository;
import org.grit.daynomy.support.SharedDatabaseTest;
import org.hibernate.Session;
import org.hibernate.engine.spi.EntityKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@ActiveProfiles("test")
@SpringBootTest
@ExtendWith(MockitoExtension.class)
class LeagueFinalizationMemoryTest extends SharedDatabaseTest {
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final LocalDate TODAY = LocalDate.of(2026, 11, 16);
  private static final Instant NOW = TODAY.atTime(12, 0).atZone(SEOUL).toInstant();

  @Mock(answer = Answers.CALLS_REAL_METHODS)
  private MockedStatic<LocalDate> dates;

  @Mock(answer = Answers.CALLS_REAL_METHODS)
  private MockedStatic<Instant> instants;

  @Autowired private JdbcTemplate jdbc;
  @Autowired private LeagueService service;
  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private WeeklyLeaderboardRepository leaderboards;

  private final AtomicInteger peakSnapshots = new AtomicInteger();
  private LocalDate firstWeek;
  private MethodInterceptor snapshotProbe;

  @BeforeEach
  void seedLargeHistoricalSnapshots() {
    // Keep the current week open so only the three historical weeks are finalized.
    dates.when(() -> LocalDate.now(SEOUL)).thenReturn(TODAY);
    instants.when(Instant::now).thenReturn(NOW);
    LocalDate current = TODAY.with(DayOfWeek.MONDAY);
    firstWeek = current.minusWeeks(3);
    jdbc.update(
        """
        insert into market_trading_days(base_date, trading, collected_at)
        select d::date, extract(isodow from d) < 6,
          case when extract(isodow from d) < 6
            then (d::date + time '17:00') at time zone 'Asia/Seoul' else null end
        from generate_series(?::date, ?::date, interval '1 day') d
        on conflict (base_date) do update
          set trading = excluded.trading, collected_at = excluded.collected_at
        """,
        Date.valueOf(firstWeek),
        Date.valueOf(current.plusDays(6)));
    Long memberId =
        jdbc.queryForObject(
            """
            insert into members(provider, provider_id, email, nickname, role, status, created_at, updated_at)
            values ('GOOGLE', 'finalization-memory', 'memory@example.invalid', 'memory', 'USER', 'ACTIVE', now(), now())
            returning id
            """,
            Long.class);
    Long profileId =
        jdbc.queryForObject(
            """
            insert into public_investor_profiles(member_id, public_id, display_name, bio,
              experience_level, risk_profile, profile_public, league_enabled, allocation_public,
              premium_detail_enabled, league_enabled_at, tracking_started_on, created_at, updated_at)
            values (?, '00000000-0000-0000-0000-000000000010', 'memory', '', 'BEGINNER', 'BALANCED',
              true, true, false, false, ?, ?, now(), now()) returning id
            """,
            Long.class,
            memberId,
            Timestamp.from(firstWeek.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant()),
            Date.valueOf(firstWeek));
    jdbc.update(
        "insert into league_participations(profile_id, started_at) values (?, ?)",
        profileId,
        Timestamp.from(firstWeek.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant()));
    String entry =
        """
        {"rank":1,"profileId":1,"weeklyReturnRate":1.00,"eightWeekReturnRate":null,
        "threeWeekReturnRate":2.00,"cumulativeReturnRate":null,"maxDrawdownRate":-1.00,
        "volatilityRate":1.00,"maxHoldingWeight":50.00,"currentHoldingWeight":50.00,
        "consecutiveRecordedWeeks":1,"decisionCount":1,"reviewCompletionRate":100.00,
        "trackingStartedOn":null}
        """;
    String entries = "[" + String.join(",", Collections.nCopies(5000, entry)) + "]";
    for (LocalDate week = firstWeek; week.isBefore(current); week = week.plusWeeks(1)) {
      for (LeagueType type : LeagueType.values()) {
        jdbc.update(
            """
            insert into weekly_leaderboards(week_start, league_type, calculation_version,
              as_of_date, finalized_at, change_reason, entries, created_at, updated_at)
            values (?, ?, 1, ?, now(), 'INITIAL_FINALIZATION', ?::jsonb, now(), now())
            """,
            Date.valueOf(week),
            type.name(),
            Date.valueOf(week.plusDays(4)),
            entries);
      }
    }
    snapshotProbe =
        call -> {
          Object result = call.proceed();
          if (!call.getMethod()
              .getName()
              .equals("findFirstByWeekStartAndLeagueTypeOrderByCalculationVersionDesc"))
            return result;
          int count =
              (int)
                  entityManager.unwrap(Session.class).getStatistics().getEntityKeys().stream()
                      .map(key -> (EntityKey) key)
                      .filter(key -> key.getEntityName().equals(WeeklyLeaderboard.class.getName()))
                      .count();
          peakSnapshots.accumulateAndGet(count, Math::max);
          return result;
        };
    ((Advised) leaderboards).addAdvice(0, snapshotProbe);
  }

  @AfterEach
  void removeSnapshotProbe() {
    if (snapshotProbe != null) ((Advised) leaderboards).removeAdvice(snapshotProbe);
  }

  @Test
  void keepsFinalizationSnapshotsBoundedWhilePersistingAllVersions() {
    service.finalizeWeeks(firstWeek);

    System.out.printf(
        "finalization_memory max_heap_bytes=%d peak_managed_snapshots=%d historical_entries=%d%n",
        Runtime.getRuntime().maxMemory(), peakSnapshots.get(), 9 * 5000);
    assertThat(peakSnapshots.get()).isPositive().isLessThanOrEqualTo(2);
    assertThat(countVersions(1)).isEqualTo(9);
    assertThat(countVersions(2)).isEqualTo(9);
    // The current participant has no shared portfolio: recalculation removes stale scores.
    assertThat(
            jdbc.queryForObject(
                "select sum(jsonb_array_length(entries)) from weekly_leaderboards where calculation_version = 2",
                Long.class))
        .isZero();
  }

  @Test
  void skipsFinalizedHistoryWithoutLoadingLargeJson() {
    service.finalizeWeeks();

    assertThat(peakSnapshots.get()).isZero();
    assertThat(countVersions(1)).isEqualTo(9);
    assertThat(countVersions(2)).isZero();
  }

  @Test
  void flushedSnapshotsStillRollBackAsOneFinalization() {
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactionManager)
                    .executeWithoutResult(
                        status -> {
                          service.finalizeWeeks(firstWeek);
                          throw new IllegalStateException("rollback whole finalization");
                        }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("rollback whole finalization");

    assertThat(countVersions(1)).isEqualTo(9);
    assertThat(countVersions(2)).isZero();
  }

  private int countVersions(int version) {
    return jdbc.queryForObject(
        "select count(*) from weekly_leaderboards where calculation_version = ?",
        Integer.class,
        version);
  }
}
