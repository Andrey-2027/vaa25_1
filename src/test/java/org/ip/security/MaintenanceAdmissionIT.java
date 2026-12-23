package org.ip.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.ip.model.Role;
import org.ip.model.User;
import org.ip.repository.UserRepository;
import org.ipro.data.EntityDataAccess;
import org.ipro.rls.AccessGrant;
import org.ipro.rls.AccessGrantRepository;
import org.ipro.rls.RlsTestFixture;
import org.ipro.telemetry.api.MaintenanceAdmissionGate;
import org.ipro.telemetry.api.MaintenancePolicy.Mode;
import org.ipro.telemetry.api.MaintenancePolicyService;
import org.ipro.telemetry.api.SessionKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.WebAttributes;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

/**
 * End-to-end Spring Security integration tests for 17-6A.3 across both filter chains:
 * Vaadin form login ({@code /login}) and stateless HTTP Basic ({@code /api/report-jpql/**}).
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "ip.test.isolation=maintenance-admission-17-6a-3",
                "spring.datasource.url=jdbc:h2:mem:maintenance-admission-17-6a-3;DB_CLOSE_DELAY=-1",
                "ipro.telemetry.maintenance.enabled=true"
        })
class MaintenanceAdmissionIT {

    private static final String BASIC_URL = "/api/report-jpql/preview";
    private static final String ADMIN_USER = "maint-admin";
    private static final String REGULAR_USER = "maint-user";
    private static final List<String> OWN_USERS = List.of(ADMIN_USER, REGULAR_USER);

    @Autowired private WebApplicationContext context;
    @Autowired private FilterChainProxy springSecurityFilterChain;
    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private EntityManager entityManager;
    @Autowired private UserRepository userRepository;
    @Autowired private EntityDataAccess access;
    @Autowired private AccessGrantRepository grants;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private MaintenancePolicyService policyService;
    @Autowired private MaintenanceAdmissionGate admissionGate;
    @Autowired private MaintenanceGateRegistration gateRegistration;

    private MockMvc mockMvc;

    @Test
    void productionSecurityChainsConfirmMaintenanceSupport() {
        assertThat(gateRegistration.isVaadinChainWired()).isTrue();
        assertThat(gateRegistration.isBasicChainWired()).isTrue();
        assertThat(gateRegistration.isActive()).isTrue();
    }

    @BeforeEach
    void setUp() {
        // MockMvc exercises real security filters without running Vaadin's servlet renderer.
        ((org.springframework.mock.web.MockServletContext) context.getServletContext())
                .registerNamedDispatcher("springServlet",
                        new org.springframework.mock.web.MockRequestDispatcher("springServlet"));
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(springSecurityFilterChain)
                .build();
        applyMaintenanceMigration();
        txTemplate().executeWithoutResult(status -> {
            Role adminRole = findOrCreateRole("ADMIN");
            Role userRole = findOrCreateRole("USER");
            createUser(ADMIN_USER, "admin-pass", Set.of(adminRole));
            createUser(REGULAR_USER, "user-pass", Set.of(userRole));
            persistGrant(REGULAR_USER, "REPORTS:JPQL_PREVIEW");
            entityManager.flush();
        });
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        applyMaintenanceMigration();
        jdbcTemplate.update("UPDATE diag_maintenance SET mode='OPEN', version=1, changed_by='SYSTEM:MIGRATION', reason='reset' WHERE policy_id=1");
        txTemplate().executeWithoutResult(status -> {
            entityManager.createQuery("delete from AccessGrant g where g.subjectKey in :keys")
                    .setParameter("keys", OWN_USERS)
                    .executeUpdate();
            for (String username : OWN_USERS) {
                userRepository.findByUsername(username).ifPresent(user ->
                        RlsTestFixture.runAsSuperuserWithRead(grants, new Class<?>[] {User.class},
                                () -> access.delete(User.class, user.getId())));
            }
            entityManager.flush();
        });
    }

    @Test
    void vaadinFormLoginBlocksRegularUserPreservesSavedUrlAndAllowsAdmin() throws Exception {
        assertThat(admissionGate.enabled()).isTrue();
        setMode(Mode.LOGIN_BLOCKED, "Обновление БД до 20:00");

        // 1) Anonymous request to a protected URL saves the target URL and redirects to /login.
        MockHttpSession userSession = new MockHttpSession();
        mockMvc.perform(get("/diagnostics")
                        .header("Accept", "text/html")
                        .session(userSession))
                .andExpect(status().is3xxRedirection());

        // 2) Wrong password during LOGIN_BLOCKED produces BadCredentialsException without revealing maintenance reason.
        CsrfToken csrf1 = fetchCsrfToken(userSession);
        mockMvc.perform(post("/login")
                        .session(userSession)
                        .param(csrf1.getParameterName(), csrf1.getToken())
                        .param("username", REGULAR_USER)
                        .param("password", "wrong-pass"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("/login?error")));
        assertThat(userSession.getAttribute(WebAttributes.AUTHENTICATION_EXCEPTION))
                .isInstanceOf(BadCredentialsException.class);
        assertThat(SessionKeys.read(userSession::getAttribute)).isNull();

        // 3) Valid password for regular user is blocked by maintenance without SecurityContext or sessionKey.
        CsrfToken csrf2 = fetchCsrfToken(userSession);
        MvcResult blockedResult = mockMvc.perform(post("/login")
                        .session(userSession)
                        .param(csrf2.getParameterName(), csrf2.getToken())
                        .param("username", REGULAR_USER)
                        .param("password", "user-pass"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("/login?error")))
                .andReturn();
        MockHttpSession afterBlocked = (MockHttpSession) blockedResult.getRequest().getSession(false);
        assertThat(afterBlocked).isNotNull();
        assertThat(afterBlocked.getAttribute(WebAttributes.AUTHENTICATION_EXCEPTION))
                .isInstanceOfSatisfying(MaintenanceLoginBlockedException.class, ex -> {
                    assertThat(ex.isPolicyUnavailable()).isFalse();
                    assertThat(ex.reason()).isEqualTo("Обновление БД до 20:00");
                });
        assertThat(afterBlocked.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY))
                .isNull();
        assertThat(SessionKeys.read(afterBlocked::getAttribute)).isNull();

        // 4) Confirmed ROLE_ADMIN logs in cleanly during LOGIN_BLOCKED and receives a sessionKey.
        MockHttpSession adminSession = new MockHttpSession();
        CsrfToken adminCsrf = fetchCsrfToken(adminSession);
        MvcResult adminLogin = mockMvc.perform(post("/login")
                        .session(adminSession)
                        .param(adminCsrf.getParameterName(), adminCsrf.getToken())
                        .param("username", ADMIN_USER)
                        .param("password", "admin-pass"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("error"))))
                .andReturn();
        MockHttpSession authenticatedAdminSession = (MockHttpSession) adminLogin.getRequest().getSession(false);
        assertThat(authenticatedAdminSession).isNotNull();
        SecurityContext adminContext = (SecurityContext) authenticatedAdminSession
                .getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        assertThat(adminContext).isNotNull();
        assertThat(adminContext.getAuthentication().getName()).isEqualTo(ADMIN_USER);
        assertThat(SessionKeys.read(authenticatedAdminSession::getAttribute)).isNotNull();

        // 5) Once reopened, the regular user logs in and returns to the saved protected URL.
        setMode(Mode.OPEN, "Работы завершены");
        CsrfToken csrf3 = fetchCsrfToken(afterBlocked);
        MvcResult openLogin = mockMvc.perform(post("/login")
                        .session(afterBlocked)
                        .param(csrf3.getParameterName(), csrf3.getToken())
                        .param("username", REGULAR_USER)
                        .param("password", "user-pass"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", org.hamcrest.Matchers.containsString("/diagnostics")))
                .andReturn();
        MockHttpSession authenticatedUserSession = (MockHttpSession) openLogin.getRequest().getSession(false);
        assertThat(SessionKeys.read(authenticatedUserSession::getAttribute)).isNotNull();
    }

    @Test
    void existingLoggedInSessionAndLogoutDoNotDependOnMaintenancePolicy() throws Exception {
        // Log in while OPEN.
        MockHttpSession session = new MockHttpSession();
        CsrfToken csrf = fetchCsrfToken(session);
        MvcResult loginResult = mockMvc.perform(post("/login")
                        .session(session)
                        .param(csrf.getParameterName(), csrf.getToken())
                        .param("username", REGULAR_USER)
                        .param("password", "user-pass"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        MockHttpSession activeSession = (MockHttpSession) loginResult.getRequest().getSession(false);
        assertThat(SessionKeys.read(activeSession::getAttribute)).isNotNull();

        // Even if policy table is dropped, existing session logout works without querying policy.
        jdbcTemplate.execute("DROP TABLE diag_maintenance");
        CsrfToken logoutCsrf = fetchCsrfToken(activeSession);
        mockMvc.perform(post("/logout")
                        .session(activeSession)
                        .param(logoutCsrf.getParameterName(), logoutCsrf.getToken()))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    void basicApiReturns503OnMaintenance401OnBadCredentialsAnd403ForAdminWithoutGrant() throws Exception {
        setMode(Mode.LOGIN_BLOCKED, "Регламентные работы Basic");

        // No credentials -> 401
        mockMvc.perform(post(BASIC_URL)
                        .contentType("application/json")
                        .content("{\"jpql\":\"select j.id from Journal j\"}"))
                .andExpect(status().isUnauthorized());

        // Wrong password -> 401 (reason not leaked)
        MvcResult badCreds = mockMvc.perform(post(BASIC_URL)
                        .header("Authorization", basic(REGULAR_USER, "wrong-pass"))
                        .contentType("application/json")
                        .content("{\"jpql\":\"select j.id from Journal j\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(badCreds.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("Регламентные работы");

        // Regular user with valid credentials -> 503 Service Unavailable, no session cookie
        MvcResult blockedBasic = mockMvc.perform(post(BASIC_URL)
                        .header("Authorization", basic(REGULAR_USER, "user-pass"))
                        .contentType("application/json")
                        .content("{\"jpql\":\"select j.id from Journal j\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MAINTENANCE_LOGIN_BLOCKED"))
                .andExpect(jsonPath("$.reason").value("Регламентные работы Basic"))
                .andReturn();
        assertThat(blockedBasic.getResponse().getHeader("Set-Cookie")).isNull();
        assertThat(blockedBasic.getResponse().getHeader("WWW-Authenticate")).isNull();

        // ROLE_ADMIN without REPORTS:JPQL_PREVIEW -> passes admission, gets 403 from controller
        mockMvc.perform(post(BASIC_URL)
                        .header("Authorization", basic(ADMIN_USER, "admin-pass"))
                        .contentType("application/json")
                        .content("{\"jpql\":\"select j.id from Journal j\"}"))
                .andExpect(status().isForbidden());

        // Missing policy row -> fail-closed 503 with neutral message (no SQL details)
        jdbcTemplate.update("DELETE FROM diag_maintenance");
        MvcResult missingRow = mockMvc.perform(post(BASIC_URL)
                        .header("Authorization", basic(REGULAR_USER, "user-pass"))
                        .contentType("application/json")
                        .content("{\"jpql\":\"select j.id from Journal j\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("MAINTENANCE_UNAVAILABLE"))
                .andReturn();
        assertThat(missingRow.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .doesNotContain("SQL")
                .doesNotContain("diag_maintenance");
    }

    private CsrfToken fetchCsrfToken(MockHttpSession session) throws Exception {
        MvcResult result = mockMvc.perform(get("/login").session(session)).andReturn();
        CsrfToken token = (CsrfToken) result.getRequest().getAttribute(CsrfToken.class.getName());
        assertThat(token).as("Spring Security CsrfToken must be present on /login").isNotNull();
        assertThat(token.getToken()).isNotBlank();
        return token;
    }

    private void setMode(Mode mode, String reason) {
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                ADMIN_USER, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        try {
            long version = policyService.read().version();
            policyService.change(version, mode, reason);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void applyMaintenanceMigration() {
        new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-maintenance-h2.sql"))
                .execute(dataSource);
    }

    private TransactionTemplate txTemplate() {
        return new TransactionTemplate(transactionManager);
    }

    private Role findOrCreateRole(String name) {
        List<Role> existing = entityManager.createQuery("select r from Role r where r.name = :name", Role.class)
                .setParameter("name", name)
                .getResultList();
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        return RlsTestFixture.callAsSuperuser(grants, () -> access.create(Role.class, new Role(name)));
    }

    private void createUser(String username, String rawPassword, Set<Role> roles) {
        if (userRepository.findByUsername(username).isPresent()) {
            return;
        }
        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(rawPassword));
        user.setEnabled(true);
        user.setRoles(roles);
        RlsTestFixture.callAsSuperuser(grants, () -> access.create(User.class, user));
    }

    private void persistGrant(String subjectKey, String dimension) {
        AccessGrant grant = new AccessGrant();
        grant.setSubjectType(AccessGrant.SubjectType.USER);
        grant.setSubjectKey(subjectKey);
        grant.setDimension(dimension);
        grant.setDimensionValueId(null);
        grant.setCanRead(true);
        grant.setCanUpdate(false);
        grant.setCanDelete(false);
        entityManager.persist(grant);
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
}
