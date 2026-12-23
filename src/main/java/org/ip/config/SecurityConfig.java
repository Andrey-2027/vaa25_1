package org.ip.config;

import com.vaadin.flow.spring.security.VaadinSecurityConfigurer;
import java.util.List;
import org.ip.security.MaintenanceBasicAuthenticationEntryPoint;
import org.ip.security.MaintenanceGateRegistration;
import org.ip.security.MaintenancePostAuthenticationChecks;
import org.ip.views.login.LoginView;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.DefaultAuthenticationEventPublisher;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * Регистрация фактической готовности проверки входа в обеих цепочках (17-6А.5).
     * Публикует capability {@code MAINTENANCE_GATE} только когда включён флаг,
     * активен {@link MaintenanceAdmissionGate} и собраны обе цепочки с общим провайдером.
     */
    @Bean
    public MaintenanceGateRegistration maintenanceGateSupport(
            ObjectProvider<MaintenanceAdmissionGate> admissionGateProvider,
            @Value("${ipro.telemetry.maintenance.enabled:false}") boolean maintenanceEnabled) {
        return new MaintenanceGateRegistration(admissionGateProvider, maintenanceEnabled);
    }

    /**
     * Общий провайдер аутентификации для Vaadin и HTTP Basic API.
     * Проверка режима обслуживания (17-6А.3) выполняется в postAuthenticationChecks
     * строго после проверки пароля, с сохранением проверки срока действия учётных данных.
     */
    @Bean
    public DaoAuthenticationProvider maintenanceDaoAuthenticationProvider(
            UserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder,
            ObjectProvider<MaintenanceAdmissionGate> admissionGateProvider,
            @Value("${ipro.telemetry.maintenance.enabled:false}") boolean maintenanceEnabled) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        provider.setPostAuthenticationChecks(
                new MaintenancePostAuthenticationChecks(admissionGateProvider, maintenanceEnabled));
        return provider;
    }

    /**
     * Отдельная stateless-цепочка для REST-эндпоинта JPQL-превью (фаза 3 плана
     * ReportJR-Jpql-Plan.md): HTTP Basic, без сессий, CSRF отключён — безопасно
     * ИМЕННО потому, что транспорт basic (каждый запрос несёт учётные данные),
     * а не cookie-сессия. Доступ всё равно требует права REPORTS:JPQL_PREVIEW
     * (проверяется в контроллере, 403 без гранта).
     */
    @Bean
    @Order(1)
    public SecurityFilterChain jpqlPreviewApiChain(
            HttpSecurity http,
            DaoAuthenticationProvider maintenanceDaoAuthenticationProvider,
            ApplicationEventPublisher eventPublisher,
            MaintenanceGateRegistration maintenanceGateSupport) throws Exception {
        AuthenticationEntryPoint entryPoint = new MaintenanceBasicAuthenticationEntryPoint();
        http
            .securityMatcher("/api/report-jpql/**")
                .authenticationManager(singleProviderManager(maintenanceDaoAuthenticationProvider, eventPublisher))
            .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
            .sessionManagement(session ->
                    session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(basic -> basic.authenticationEntryPoint(entryPoint))
                .exceptionHandling(ex -> ex.authenticationEntryPoint(entryPoint));
        SecurityFilterChain chain = http.build();
        maintenanceGateSupport.markBasicChainWired();
        return chain;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            DaoAuthenticationProvider maintenanceDaoAuthenticationProvider,
            ApplicationEventPublisher eventPublisher,
            MaintenanceGateRegistration maintenanceGateSupport) throws Exception {
        http
                .authenticationManager(singleProviderManager(maintenanceDaoAuthenticationProvider, eventPublisher))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/h2-console/**").permitAll()
                // Страница ошибок Boot: без этого любая ошибка сервера маскируется 403
                .requestMatchers("/error").permitAll()
            )
            // Превью отчётов (iframe с PDF из StreamResource) same-origin:
            // X-Frame-Options по умолчанию DENY блокировал бы встроенный фрейм.
            .headers(headers -> headers.frameOptions(frame -> frame.sameOrigin()))
            .with(VaadinSecurityConfigurer.vaadin(), configurer -> {
                configurer.loginView(LoginView.class);
            });
        SecurityFilterChain chain = http.build();
        maintenanceGateSupport.markVaadinChainWired();
        return chain;
    }

    private static ProviderManager singleProviderManager(
            DaoAuthenticationProvider provider,
            ApplicationEventPublisher eventPublisher) {
        ProviderManager manager = new ProviderManager(List.of(provider));
        manager.setAuthenticationEventPublisher(new DefaultAuthenticationEventPublisher(eventPublisher));
        return manager;
    }
}
