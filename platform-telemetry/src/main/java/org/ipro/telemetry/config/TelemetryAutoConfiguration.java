package org.ipro.telemetry.config;

import org.ipro.telemetry.api.EventSink;
import org.ipro.telemetry.api.RegistryReader;
import org.ipro.telemetry.api.Telemetry;
import org.ipro.telemetry.api.TelemetryShutdownPublisher;
import org.ipro.telemetry.api.TraceService;
import org.ipro.telemetry.api.UserContext;
import org.ipro.telemetry.core.AppLifecycleLogger;
import org.ipro.telemetry.core.AsyncEventSink;
import org.ipro.telemetry.core.CompositeOperationHandler;
import org.ipro.telemetry.core.DbClock;
import org.ipro.telemetry.core.ExecutionTimeAspect;
import org.ipro.telemetry.core.FieldAuditBridge;
import org.ipro.telemetry.core.FieldAuditOperationHandler;
import org.ipro.telemetry.core.FieldAuditQueryService;
import org.ipro.telemetry.core.HttpSessionPresenceListener;
import org.ipro.telemetry.core.JournalQueryService;
import org.ipro.telemetry.core.JournalSearchService;
import org.ipro.telemetry.core.LocalPresenceRegistry;
import org.ipro.telemetry.core.NoopEventSink;
import org.ipro.telemetry.core.OperationCompletionHandler;
import org.ipro.telemetry.core.OperationContext;
import org.ipro.telemetry.core.PerfCounterStore;
import org.ipro.telemetry.core.RetentionPurgeJob;
import org.ipro.telemetry.core.RegistryPublication;
import org.ipro.telemetry.core.RegistryReadService;
import org.ipro.telemetry.core.SecurityEventLogger;
import org.ipro.telemetry.core.SlowOperationHandler;
import org.ipro.telemetry.core.SqlTimingBridge;
import org.ipro.telemetry.core.TelemetryBridge;
import org.ipro.telemetry.core.TelemetryGuard;
import org.ipro.telemetry.core.TelemetryRunIdentity;
import org.ipro.telemetry.core.TelemetryShutdownLifecycle;
import org.ipro.telemetry.core.TelemetryService;
import org.ipro.telemetry.core.TraceDumpHandler;
import org.ipro.telemetry.core.TraceRequestFilter;
import org.ipro.telemetry.core.TraceServiceImpl;
import org.ipro.telemetry.core.WindowReporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Auto-Configuration подсистемы телеметрии. Пакеты org.ipro.telemetry.*
 * не попадают в component-scan приложения (базовый пакет org.ip), поэтому
 * все бины регистрируются здесь — это же гарантирует выключение
 * подсистемы целиком при ipro.telemetry.enabled=false.
 *
 * <p>D2 → D3 (пара `telemetry` + `rls`): конфигурация больше не называет ни одного типа RLS.
 * Адаптер {@code RlsBypassAudit} переехал на сторону RLS (там же живёт канарейка SQL), а
 * наблюдатели стейтментов приходят через нейтральный шов
 * {@link org.ipro.telemetry.core.SqlStatementAuditBridge}. До этого подсистема наблюдения
 * физически не поднималась в развёртывании без подсистемы принуждения.</p>
 *
 * <p>D2 → D3 (срез platform-telemetry): подсистема выехала в собственный артефакт, поэтому
 * здесь же объявляются её {@code @EntityScan} и {@code @EnableJpaRepositories} — модуль
 * владеет своими пакетами, приложение и платформенный хаб {@code RlsAutoConfiguration}
 * их больше не перечисляют. Vaadin-адаптеры ({@code TelemetryVaadinInitListener},
 * {@code TelemetryErrorHandler}) в модуль не входят — они живут в дереве приложения
 * ({@code org.ipro.vaadin.telemetry} в platform-vaadin после D3.5.4), модуль остаётся без
 * зависимости на UI.</p>
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "ipro.telemetry", name = "enabled",
        havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(TelemetryProperties.class)
@EnableScheduling
@EntityScan("org.ipro.telemetry.model")
@EnableJpaRepositories("org.ipro.telemetry.repository")
public class TelemetryAutoConfiguration {

    private final TelemetryProperties properties;

    public TelemetryAutoConfiguration(TelemetryProperties properties) {
        this.properties = properties;
    }

    @Bean
    @ConditionalOnMissingBean
    public UserContext telemetryUserContext() {
        return UserContext.defaultInstance();
    }

    @Bean
    public PerfCounterStore perfCounterStore() {
        return new PerfCounterStore(properties.getL0WindowSeconds(), properties.getMethodThresholdMs(),
                properties.getActionThresholdMs(), properties.getSqlThresholdMs());
    }

    // Sink и владелец статического моста объявлены в SinkConfiguration ниже: у них отдельный
    // предмет (lifecycle статической ячейки), и он проверяется контейнером отдельно от подсистемы.

    @Bean
    public OperationCompletionHandler operationCompletionHandler(EventSink eventSink) {
        SlowOperationHandler slow = new SlowOperationHandler(properties.getMethodThresholdMs(),
                properties.getActionThresholdMs(), properties.getN1Threshold(), eventSink);
        TraceDumpHandler dump = new TraceDumpHandler(eventSink, properties.getN1Threshold());
        FieldAuditOperationHandler fieldAudit = new FieldAuditOperationHandler(eventSink);
        return new CompositeOperationHandler(List.of(slow, dump, fieldAudit));
    }

    @Bean
    TelemetryRunIdentity telemetryRunIdentity(ObjectProvider<BuildProperties> buildProperties) {
        return runIdentity(buildProperties.getIfAvailable());
    }

    @Bean
    DbClock dbClock(JdbcTemplate jdbc,
                    @Value("${ipro.telemetry.db-clock.stale-after:60s}") String staleAfter,
                    @Value("${ipro.telemetry.db-clock.max-round-trip:2s}") String maxRoundTrip,
                    @Value("${ipro.telemetry.db-clock.query-timeout-seconds:2}") int queryTimeoutSeconds) {
        return new DbClock(jdbc.getDataSource(), DurationStyle.detectAndParse(staleAfter),
                DurationStyle.detectAndParse(maxRoundTrip), queryTimeoutSeconds);
    }

    private TelemetryRunIdentity runIdentity(BuildProperties buildProperties) {
        String build = properties.getBuild();
        if (build == null || build.isBlank()) {
            build = buildProperties == null || buildProperties.getTime() == null
                    ? null : buildProperties.getVersion() + "@" + buildProperties.getTime();
        }
        return new TelemetryRunIdentity(properties.getInstanceId(), properties.getKind(), build);
    }

    @Bean
    ApplicationListener<WebServerInitializedEvent> telemetryWebServerListener(
            ApplicationContext context, TelemetryRunIdentity identity) {
        return new ApplicationListener<>() {
            @Override
            public void onApplicationEvent(WebServerInitializedEvent event) {
                if (event.getApplicationContext() == context) {
                    identity.webServerStarted(event.getWebServer().getPort());
                }
            }
        };
    }

    public OperationContext operationContext(PerfCounterStore perfCounterStore,
                                             UserContext userContext,
                                             OperationCompletionHandler completionHandler) {
        return operationContext(perfCounterStore, userContext, completionHandler, runIdentity(null));
    }

    OperationContext operationContext(PerfCounterStore perfCounterStore, UserContext userContext,
                                      OperationCompletionHandler completionHandler, TelemetryRunIdentity identity) {
        return createOperationContext(perfCounterStore, userContext, completionHandler, identity, null);
    }

    @Bean
    OperationContext operationContext(PerfCounterStore perfCounterStore, UserContext userContext,
                                      OperationCompletionHandler completionHandler, TelemetryRunIdentity identity,
                                      ObjectProvider<LocalPresenceRegistry> presence, TraceService traceService) {
        return createOperationContext(perfCounterStore, userContext, completionHandler, identity,
                presence.getIfAvailable(), traceService);
    }

    private OperationContext createOperationContext(PerfCounterStore perfCounterStore, UserContext userContext,
                                                     OperationCompletionHandler completionHandler,
                                                     TelemetryRunIdentity identity, LocalPresenceRegistry presence) {
        return createOperationContext(perfCounterStore, userContext, completionHandler, identity, presence, null);
    }

    private OperationContext createOperationContext(PerfCounterStore perfCounterStore, UserContext userContext,
                                                     OperationCompletionHandler completionHandler,
                                                     TelemetryRunIdentity identity, LocalPresenceRegistry presence,
                                                     TraceService traceService) {
        TelemetryGuard.setEnabled(properties.isEnabled());
        FieldAuditBridge.configure(csvSet(properties.getFieldAudit().getEntities()),
                csvSet(properties.getFieldAudit().getRedactFields()));
        OperationContext operationContext = new OperationContext(identity, perfCounterStore, userContext,
                completionHandler, properties.getFrameLimit(), new org.ipro.telemetry.api.TraceLimits(
                    properties.getTraceSqlLimit(), properties.getTraceSqlMaxLength(), properties.getTracePayloadMaxBytes()),
                properties.getSql().isSummaryEnabled(), presence, traceService);
        SqlTimingBridge.setOperationContext(operationContext);
        return operationContext;
    }

    @Bean
    @ConditionalOnProperty(prefix = "ipro.telemetry.registry", name = "enabled", havingValue = "true")
    LocalPresenceRegistry localPresenceRegistry(DbClock clock) {
        return new LocalPresenceRegistry(clock);
    }

    @Bean
    @ConditionalOnProperty(prefix = "ipro.telemetry.registry", name = "enabled", havingValue = "true")
    ServletListenerRegistrationBean<HttpSessionPresenceListener> httpSessionPresenceListener(LocalPresenceRegistry registry,
            ObjectProvider<org.ipro.telemetry.core.HttpSessionTargets> targets) {
        return new ServletListenerRegistrationBean<>(new HttpSessionPresenceListener(registry, targets.getIfAvailable()));
    }

    @Bean
    public ExecutionTimeAspect executionTimeAspect(OperationContext operationContext) {
        return new ExecutionTimeAspect(operationContext, properties.isEntityDataEnabled());
    }

    @Bean
    public Telemetry telemetryService(OperationContext operationContext) {
        TelemetryService telemetryService = new TelemetryService(operationContext);
        TelemetryBridge.set(telemetryService);
        return telemetryService;
    }

    @Bean
    public SecurityEventLogger securityEventLogger(EventSink eventSink) {
        return new SecurityEventLogger(eventSink);
    }

    @Bean
    public AppLifecycleLogger appLifecycleLogger(EventSink eventSink) {
        return new AppLifecycleLogger(eventSink, properties.getAppName());
    }

    @Bean
    public FilterRegistrationBean<TraceRequestFilter> traceRequestFilter(TraceService traceService) {
        FilterRegistrationBean<TraceRequestFilter> registration =
                new FilterRegistrationBean<>(new TraceRequestFilter(traceService));
        registration.addUrlPatterns("/*");
        registration.setName("telemetryTraceRequestFilter");
        registration.setOrder(1);
        return registration;
    }

    TraceServiceImpl createTraceService(JdbcTemplate jdbcTemplate, EventSink eventSink, DbClock clock,
            @Value("${ipro.telemetry.registry.enabled:false}") String registryEnabled,
            @Value("${ipro.telemetry.registry.trace-sync.enabled:false}") boolean traceSyncEnabled) {
        return new TraceServiceImpl(jdbcTemplate, () -> eventSink, properties.isDbJournal(), clock,
                "true".equalsIgnoreCase(registryEnabled) && traceSyncEnabled);
    }

    @Bean("traceService")
    TraceServiceImpl configuredTraceService(JdbcTemplate jdbcTemplate, EventSink eventSink, DbClock clock,
            @Value("${ipro.telemetry.registry.enabled:false}") boolean registryEnabled,
            @Value("${ipro.telemetry.registry.trace-sync.enabled:false}") boolean traceSyncEnabled,
            @Value("${ipro.telemetry.registry.session-trace.enabled:false}") boolean sessionTraceEnabled,
            @Value("${ipro.telemetry.registry.stale-after:60s}") String targetStaleAfter,
            ObjectProvider<LocalPresenceRegistry> presence) {
        var service = new TraceServiceImpl(jdbcTemplate, () -> eventSink, properties.isDbJournal(), clock,
                registryEnabled && traceSyncEnabled, sessionTraceEnabled, presence.getIfAvailable());
        service.setTargetStaleAfter(DurationStyle.detectAndParse(targetStaleAfter));
        return service;
    }

    @Bean
    org.ipro.telemetry.api.SessionTerminationService sessionTerminationService(JdbcTemplate jdbc, DbClock clock, EventSink auditSink,
            @Value("${ipro.telemetry.registry.enabled:false}") boolean registryEnabled,
            @Value("${ipro.telemetry.registry.session-termination.enabled:false}") boolean enabled,
            @Value("${ipro.telemetry.registry.session-termination.request-ttl:3m}") String requestTtl,
            @Value("${ipro.telemetry.registry.stale-after:60s}") String staleAfter,
            @Value("${ipro.telemetry.registry.query-timeout-seconds:2}") int querySeconds,
            @Value("${ipro.telemetry.registry.lock-timeout-millis:500}") int lockMillis,
            @Value("${ipro.telemetry.registry.transaction-timeout-seconds:5}") int transactionSeconds) {
        if (enabled && !registryEnabled) throw new IllegalArgumentException("Session termination requires the registry");
        return new org.ipro.telemetry.core.SessionTerminationServiceImpl(jdbc, clock, enabled,
                DurationStyle.detectAndParse(requestTtl), DurationStyle.detectAndParse(staleAfter), querySeconds, lockMillis, transactionSeconds, auditSink);
    }

    @Bean
    org.ipro.telemetry.api.MaintenancePolicyService maintenancePolicyService(JdbcTemplate jdbc, DbClock clock, EventSink auditSink,
            @Value("${ipro.telemetry.maintenance.enabled:false}") boolean enabled,
            @Value("${ipro.telemetry.maintenance.query-timeout-seconds:2}") int querySeconds,
            @Value("${ipro.telemetry.maintenance.lock-timeout-millis:500}") int lockMillis,
            @Value("${ipro.telemetry.maintenance.transaction-timeout-seconds:5}") int transactionSeconds) {
        return new org.ipro.telemetry.core.MaintenancePolicyServiceImpl(jdbc, clock, auditSink, enabled,
                querySeconds, lockMillis, transactionSeconds);
    }

    @Bean
    @ConditionalOnMissingBean(org.ipro.telemetry.api.MaintenanceAdmissionGate.class)
    org.ipro.telemetry.api.MaintenanceAdmissionGate maintenanceAdmissionGate(
            org.ipro.telemetry.api.MaintenancePolicyService service) {
        if (service instanceof org.ipro.telemetry.core.MaintenancePolicyServiceImpl gate) {
            return new org.ipro.telemetry.api.MaintenanceAdmissionGate() {
                @Override public boolean enabled() { return gate.enabled(); }
                @Override public Decision check(boolean admin) { return gate.check(admin); }
            };
        }
        return new org.ipro.telemetry.api.MaintenanceAdmissionGate() {
            @Override public boolean enabled() { return service.enabled(); }
            @Override public Decision check(boolean admin) {
                return !service.enabled() || admin
                        ? Decision.allow()
                        : Decision.unavailable();
            }
        };
    }

    @Bean
    @ConditionalOnProperty(prefix="ipro.telemetry.registry.session-termination",name="enabled",havingValue="true")
    org.ipro.telemetry.core.SessionCommandExecutor sessionCommandExecutor(JdbcTemplate jdbc,DbClock clock,
            LocalPresenceRegistry presence,TelemetryRunIdentity identity, EventSink auditSink,
            @Value("${server.servlet.session.persistent:false}") boolean persistentSessions,
            @Value("${ipro.telemetry.registry.poll-interval:15s}") String interval,
            @Value("${ipro.telemetry.registry.max-backoff:60s}") String commandMaxBackoff,
            @Value("${ipro.telemetry.registry.session-termination.batch-size:32}") int batchSize,
            @Value("${ipro.telemetry.registry.session-termination.max-unconfirmed:256}") int maximumUnconfirmed,
            @Value("${ipro.telemetry.registry.query-timeout-seconds:2}") int querySeconds,
            @Value("${ipro.telemetry.registry.lock-timeout-millis:500}") int lockMillis,
            @Value("${ipro.telemetry.registry.transaction-timeout-seconds:5}") int transactionSeconds) {
        if (persistentSessions) throw new IllegalArgumentException("Session termination requires disabled HTTP session persistence");
        return new org.ipro.telemetry.core.SessionCommandExecutor(jdbc.getDataSource(),clock,presence,identity,
                DurationStyle.detectAndParse(interval),batchSize,maximumUnconfirmed,querySeconds,lockMillis,transactionSeconds,auditSink,
                DurationStyle.detectAndParse(commandMaxBackoff));
    }
    @Bean
    @ConditionalOnProperty(prefix="ipro.telemetry.registry.session-termination",name="enabled",havingValue="true")
    FilterRegistrationBean<org.ipro.telemetry.core.SessionRevocationFilter> sessionRevocationFilter(LocalPresenceRegistry presence) {
        var registration=new FilterRegistrationBean<>(new org.ipro.telemetry.core.SessionRevocationFilter(presence));
        registration.setName("telemetrySessionRevocationFilter"); registration.addUrlPatterns("/*"); registration.setOrder(0);
        return registration;
    }

    @Bean
    @ConditionalOnProperty(prefix="ipro.telemetry.registry.session-termination",name="enabled",havingValue="true")
    FilterRegistrationBean<jakarta.servlet.Filter> sessionIdentityCaptureFilter() {
        var registration = new FilterRegistrationBean<>(org.ipro.telemetry.core.SessionRevocationFilter.identityCapture());
        registration.setName("telemetrySessionIdentityCapture"); registration.addUrlPatterns("/*"); registration.setOrder(-101);
        return registration;
    }
    @Bean
    @ConditionalOnProperty(prefix="ipro.telemetry.registry.session-termination",name="enabled",havingValue="true")
    org.springframework.beans.factory.SmartInitializingSingleton sessionCommandSupport(RegistryPublication publication,
            org.ipro.telemetry.core.SessionCommandExecutor executor) {
        return () -> publication.setSessionCommands(executor);
    }

    @Bean
    @ConditionalOnProperty(prefix = "ipro.telemetry.registry", name = "enabled", havingValue = "true")
    org.springframework.beans.factory.SmartInitializingSingleton maintenanceGatePublicationSupport(
            RegistryPublication publication,
            ObjectProvider<org.ipro.telemetry.api.MaintenanceGateSupport> supportProvider,
            ObjectProvider<org.ipro.telemetry.api.MaintenanceAdmissionGate> gateProvider) {
        return () -> publication.setMaintenanceGate(() -> {
            var support = supportProvider.getIfAvailable();
            var gate = gateProvider.getIfAvailable();
            return support != null && support.isActive() && gate != null && gate.enabled();
        });
    }

    @Bean
    @ConditionalOnProperty(prefix="ipro.telemetry.registry.session-termination",name="enabled",havingValue="true")
    org.ipro.telemetry.core.HttpSessionTargets httpSessionTargets() { return new org.ipro.telemetry.core.HttpSessionTargets(); }

    @Bean
    @ConditionalOnProperty(prefix="ipro.telemetry.registry.session-termination",name="enabled",havingValue="true")
    org.ipro.telemetry.core.SessionClosingService sessionClosingService(LocalPresenceRegistry presence,
            org.ipro.telemetry.api.SessionTerminator terminator, TelemetryRunIdentity identity,
            @Value("${ipro.telemetry.registry.session-termination.close-interval:1s}") String interval,
            @Value("${ipro.telemetry.registry.close-warning:10m}") String warning,
            @Value("${ipro.telemetry.registry.session-termination.close-batch-size:32}") int batchSize,
            @Value("${ipro.telemetry.registry.session-termination.max-close-attempts:256}") int maximumAttempts) {
        return new org.ipro.telemetry.core.SessionClosingService(presence, terminator, identity,
                DurationStyle.detectAndParse(interval), DurationStyle.detectAndParse(warning), batchSize, maximumAttempts);
    }

    public TraceService traceService(JdbcTemplate jdbcTemplate) {
        return new TraceServiceImpl(jdbcTemplate, TelemetryBridge::getSink, properties.isDbJournal());
    }

    public JournalQueryService journalQueryService(JdbcTemplate jdbcTemplate) {
        return new JournalQueryService(jdbcTemplate);
    }

    @Bean
    public org.ipro.telemetry.api.OperationJournal operationJournal(JdbcTemplate jdbcTemplate) {
        return new org.ipro.telemetry.core.OperationJournalService(jdbcTemplate);
    }

    public JournalQueryService journalQueryService(JdbcTemplate jdbcTemplate,
            org.springframework.beans.factory.ObjectProvider<RetentionPurgeJob> retention) {
        return new JournalQueryService(jdbcTemplate, retention.getIfAvailable());
    }

    @Bean("journalQueryService")
    JournalQueryService createJournalQueryService(JdbcTemplate jdbcTemplate,
            ObjectProvider<RetentionPurgeJob> retention, EventSink sink, TelemetryRunIdentity identity,
            ObjectProvider<RegistryPublication> registry) {
        return new JournalQueryService(jdbcTemplate, retention.getIfAvailable(), () -> sink, identity,
                () -> {
                    var publisher = registry.getIfAvailable();
                    return publisher == null ? null : publisher.health();
                });
    }

    @Bean
    @ConditionalOnProperty(prefix = "ipro.telemetry.registry", name = "enabled", havingValue = "true")
    RegistryPublication registryPublication(JdbcTemplate jdbc, DbClock clock, TelemetryRunIdentity identity, EventSink sink,
            TraceServiceImpl trace, LocalPresenceRegistry presence,
            @Value("${ipro.telemetry.registry.poll-interval:15s}") String interval,
            @Value("${ipro.telemetry.registry.stale-after:60s}") String staleAfter,
            @Value("${ipro.telemetry.registry.max-backoff:60s}") String maxBackoff,
            @Value("${ipro.telemetry.registry.query-timeout-seconds:2}") int querySeconds,
            @Value("${ipro.telemetry.registry.lock-timeout-millis:500}") int lockMillis,
            @Value("${ipro.telemetry.registry.transaction-timeout-seconds:5}") int transactionSeconds,
            @Value("${ipro.telemetry.registry.delete-after:7d}") String deleteAfter) {
        return new RegistryPublication(jdbc.getDataSource(), clock, identity, sink, DurationStyle.detectAndParse(interval),
                DurationStyle.detectAndParse(staleAfter), DurationStyle.detectAndParse(maxBackoff),
                querySeconds, lockMillis, transactionSeconds, trace, DurationStyle.detectAndParse(deleteAfter), presence);
    }

    @Bean
    RegistryReader registryReader(JdbcTemplate jdbc, DbClock clock,
            @Value("${ipro.telemetry.registry.enabled:false}") boolean enabled,
            @Value("${ipro.telemetry.registry.hide-after:12h}") String hideAfter,
            @Value("${ipro.telemetry.registry.read-limit:5000}") int readLimit,
            @Value("${ipro.telemetry.registry.query-timeout-seconds:2}") int querySeconds,
            @Value("${ipro.telemetry.registry.lock-timeout-millis:500}") int lockMillis,
            @Value("${ipro.telemetry.registry.transaction-timeout-seconds:5}") int transactionSeconds,
            @Value("${ipro.telemetry.registry.session-trace.enabled:false}") boolean traceApplications) {
        return new RegistryReadService(jdbc.getDataSource(), clock, enabled, DurationStyle.detectAndParse(hideAfter),
                readLimit, querySeconds, lockMillis, transactionSeconds, traceApplications);
    }

    @Bean
    public JournalSearchService journalSearchService(
            org.ipro.telemetry.repository.OperationLogRepository operationLogRepository,
            JdbcTemplate jdbcTemplate) {
        return new JournalSearchService(operationLogRepository, jdbcTemplate);
    }

    @Bean
    public org.ipro.telemetry.api.FieldAuditPolicy fieldAuditPolicy() {
        return FieldAuditBridge::captures;
    }

    @Bean
    public FieldAuditQueryService fieldAuditQueryService(JdbcTemplate jdbcTemplate) {
        FieldAuditQueryService service = new FieldAuditQueryService(jdbcTemplate);
        FieldAuditBridge.setQueryService(service);
        return service;
    }

    @Bean
    @ConditionalOnProperty(prefix = "ipro.telemetry", name = "trace-self-test",
            havingValue = "true")
    public TraceSelfTest traceSelfTest(jakarta.persistence.EntityManagerFactory entityManagerFactory,
                                       PlatformTransactionManager transactionManager,
                                       Telemetry telemetry) {
        return new TraceSelfTest(entityManagerFactory, transactionManager, telemetry);
    }

    @Bean(destroyMethod = "close")
    public WindowReporter windowReporter(PerfCounterStore perfCounterStore, EventSink eventSink,
            OperationContext operationContext,
            @org.springframework.beans.factory.annotation.Value("${spring.lifecycle.timeout-per-shutdown-phase:30s}") String timeout) {
        return new WindowReporter(operationContext, perfCounterStore, properties.getL0WindowSeconds(), eventSink,
                org.springframework.boot.convert.DurationStyle.detectAndParse(timeout));
    }

    public WindowReporter windowReporter(PerfCounterStore perfCounterStore,
                                         EventSink eventSink, OperationContext operationContext) {
        return windowReporter(perfCounterStore, eventSink, operationContext, "30s");
    }

    @Bean
    public TelemetryShutdownLifecycle telemetryShutdownLifecycle(OperationContext context,
            @org.springframework.beans.factory.annotation.Value("${spring.lifecycle.timeout-per-shutdown-phase:30s}") String timeout) {
        return new TelemetryShutdownLifecycle(context, org.springframework.boot.convert.DurationStyle.detectAndParse(timeout));
    }

    @Configuration(proxyBeanMethods = false)
    static class ShutdownConfiguration {

        private static final Logger log = LoggerFactory.getLogger(ShutdownConfiguration.class);

        @Bean
        DisposableBean telemetryShutdownPublication(WindowReporter reporter, Optional<TelemetryShutdownPublisher> publisher,
                Optional<RegistryPublication> registry,
                @Value("${ipro.telemetry.shutdown-publication-timeout:5s}") String timeout) {
            long timeoutNanos = DurationStyle.detectAndParse(timeout).toNanos();
            if (timeoutNanos <= 0) {
                throw new IllegalArgumentException("ipro.telemetry.shutdown-publication-timeout must be positive");
            }
            // The shutdown callback runs before destruction of both the reporter and the publisher's dependencies.
            return () -> {
                reporter.shutdown();
                if (registry.isPresent() || publisher.isPresent()) {
                    publish(() -> {
                        try {
                            registry.ifPresent(RegistryPublication::publishOnShutdown);
                        } finally {
                            publisher.ifPresent(TelemetryShutdownPublisher::publishOnShutdown);
                        }
                    }, timeoutNanos);
                }
            };
        }

        private static void publish(TelemetryShutdownPublisher publisher, long timeoutNanos) {
            var task = new FutureTask<Void>(publisher::publishOnShutdown, null);
            Thread.ofVirtual().name("telemetry-shutdown-publisher").start(task);
            try {
                task.get(timeoutNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                task.cancel(true);
                log.warn("Telemetry shutdown publication timed out after {}. Continuing shutdown.",
                        Duration.ofNanos(timeoutNanos));
            } catch (InterruptedException e) {
                task.cancel(true);
                Thread.currentThread().interrupt();
                log.warn("Wait for telemetry shutdown publication was interrupted");
            } catch (ExecutionException e) {
                log.warn("Telemetry shutdown publication failed", e.getCause());
            }
        }
    }

    public RetentionPurgeJob retentionPurgeJob(JdbcTemplate jdbcTemplate) {
        TelemetryProperties.Retention retention = properties.getRetention();
        return new RetentionPurgeJob(jdbcTemplate,
                retention.getEventsDays(), retention.getSecurityDays(),
                retention.getStatsDays(),
                retention.getFieldAuditDays(), retention.getTraceHours());
    }

    public RetentionPurgeJob retentionPurgeJob(JdbcTemplate jdbcTemplate, OperationContext context,
                                               String cron) {
        TelemetryProperties.Retention retention = properties.getRetention();
        return new RetentionPurgeJob(jdbcTemplate, retention.getEventsDays(), retention.getSecurityDays(),
                retention.getStatsDays(), retention.getFieldAuditDays(), retention.getTraceHours(), context.origin().runId(), cron);
    }

    @Bean
    @ConditionalOnProperty(prefix = "ipro.telemetry.retention", name = "purge-enabled",
            havingValue = "true", matchIfMissing = true)
    RetentionPurgeJob retentionPurgeJob(JdbcTemplate jdbcTemplate, OperationContext context, DbClock clock,
            @org.springframework.beans.factory.annotation.Value("${ipro.telemetry.retention.cron:0 0 3 * * *}") String cron) {
        TelemetryProperties.Retention retention = properties.getRetention();
        return new RetentionPurgeJob(jdbcTemplate, retention.getEventsDays(), retention.getSecurityDays(),
                retention.getStatsDays(), retention.getFieldAuditDays(), retention.getTraceHours(),
                context.origin().runId(), cron, clock);
    }

    @Bean
    @ConditionalOnProperty(prefix = "ipro.telemetry", name = "field-audit-self-test",
            havingValue = "true")
    public FieldAuditSelfTest fieldAuditSelfTest(jakarta.persistence.EntityManagerFactory entityManagerFactory,
                                                 PlatformTransactionManager transactionManager,
                                                 Telemetry telemetry,
                                                 JdbcTemplate jdbcTemplate) {
        return new FieldAuditSelfTest(entityManagerFactory, transactionManager, telemetry, jdbcTemplate);
    }

    /**
     * Sink подсистемы и владелец статического моста.
     *
     * <p><b>Почему это отдельная конфигурация (D3.5.6).</b> Здесь единственное место, которое
     * пишет в {@link TelemetryBridge}, и единственное, которое обязано его освобождать. Пока
     * установка жила в тех же {@code @Bean}-методах, что и создание sink'а, владение было неотделимо
     * от побочного эффекта: ячейка заполнялась тем бином, который создали первым, и не очищалась
     * никогда — после закрытия контекста мост указывал на закрытый {@code AsyncEventSink}, а события
     * молча терялись. Отдельная конфигурация делает этот предмет проверяемым контейнером без
     * подъёма всей подсистемы: JPA-репозитории требуют настоящей метамодели, поэтому полный
     * контекст в тесте не поднимается.</p>
     *
     * <p><b>Member-класс, а не отдельный файл — тоже часть контракта.</b> Условие применимости
     * подсистемы ({@code ipro.telemetry.enabled}) объявлено на внешнем классе, и member-класс
     * пропускается вместе с ним. Вынесенный в отдельный файл, он поднимался бы при выключенной
     * телеметрии.</p>
     */
    @Configuration(proxyBeanMethods = false)
    static class SinkConfiguration {

        /**
         * {@code @ConditionalOnMissingBean} — потому что «default/custom» это обещание, а не
         * пожелание. Без него пользовательский sink давал два бина одного типа, и исход зависел от
         * направления инъекции: падение на неоднозначности либо (с {@code @Primary}) тихая работа
         * с приёмником, на который мост не смотрел.
         */
        @Bean(destroyMethod = "close")
        @ConditionalOnProperty(prefix = "ipro.telemetry", name = "db-journal",
                havingValue = "true", matchIfMissing = true)
        @ConditionalOnMissingBean(EventSink.class)
        public EventSink telemetryEventSink(JdbcTemplate jdbcTemplate,
                                            PlatformTransactionManager transactionManager,
                                            TelemetryProperties properties) {
            return new AsyncEventSink(jdbcTemplate, transactionManager,
                    properties.getQueueSize());
        }

        @Bean
        @ConditionalOnMissingBean(EventSink.class)
        public EventSink noopTelemetryEventSink() {
            return NoopEventSink.INSTANCE;
        }

        /**
         * Единственный владелец моста: устанавливает <b>разрешённый</b> sink (свой или
         * пользовательский) и снимает его адресно при закрытии контекста.
         */
        @Bean
        TelemetrySinkOwner telemetrySinkOwner(EventSink eventSink) {
            return new TelemetrySinkOwner(eventSink);
        }
    }

    /**
     * Владелец статической ячейки моста. Непубличный: это деталь wiring'а, а не контракт модуля
     * (публичный тип попал бы в baseline телеметрии и расширил бы известный долг D3.3).
     */
    static final class TelemetrySinkOwner implements DisposableBean {

        private final EventSink installed;

        TelemetrySinkOwner(EventSink eventSink) {
            this.installed = eventSink;
            TelemetryBridge.setSink(eventSink);
        }

        @Override
        public void destroy() {
            TelemetryBridge.clearSink(installed);
        }
    }

    private static java.util.Set<String> csvSet(String value) {
        java.util.Set<String> result = new java.util.HashSet<>();
        if (value != null) {
            for (String item : value.split(",")) {
                if (!item.isBlank()) {
                    result.add(item.trim());
                }
            }
        }
        return result;
    }
}
