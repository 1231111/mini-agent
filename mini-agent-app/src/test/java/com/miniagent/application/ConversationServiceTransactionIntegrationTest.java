package com.miniagent.application;

import com.miniagent.agent.context.SessionHistoryVectorStore;
import com.miniagent.agent.planner.EvidenceSnapshotStore;
import com.miniagent.common.context.OwnerContext;
import com.miniagent.common.event.SessionEvictedEvent;
import com.miniagent.config.entity.User;
import com.miniagent.config.repository.ChatConversationRepository;
import com.miniagent.config.repository.ChatMessageRepository;
import com.miniagent.config.repository.ChatTaskRepository;
import com.miniagent.config.service.AuthService;
import com.miniagent.config.service.DatabaseConversationStore;
import com.miniagent.config.service.DbSharedAskPersistence;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.event.EventListener;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Spring JPA/JDBC transaction integration, independent of external services. */
class ConversationServiceTransactionIntegrationTest {
    @Test
    void deletionJoinsJpaAndJdbcAndPublishesOnlyAfterCommit() {
        try (var evidenceStore = mockStatic(EvidenceSnapshotStore.class);
             var context = new AnnotationConfigApplicationContext()) {
            // Register an already-created mock before refresh so Spring does
            // not autowire the concrete service's production collaborators.
            AuthService auth = mock(AuthService.class);
            User user = new User();
            user.setId(7L);
            user.setTenantId(3L);
            when(auth.getUserById(7L)).thenReturn(Optional.of(user));
            context.getBeanFactory().registerSingleton("authService", auth);
            context.register(Config.class);
            context.refresh();
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            seed(jdbc);
            ConversationService service = context.getBean(ConversationService.class);
            assertThat(AopUtils.isAopProxy(service)).isTrue();
            EventCapture events = context.getBean(EventCapture.class);
            SessionHistoryVectorStore vectors = context.getBean(SessionHistoryVectorStore.class);
            TransactionTemplate tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));

            tx.executeWithoutResult(status -> {
                assertThat(service.deleteConversationForUser(7L, "session-1")).isTrue();
                EntityManagerFactoryUtils.getTransactionalEntityManager(context.getBean(EntityManagerFactory.class)).flush();
                assertState(jdbc, true, true, 0);
                assertThat(events.events).isEmpty();
                verifyNoInteractions(vectors);
                evidenceStore.verifyNoInteractions();
                status.setRollbackOnly();
            });
            assertState(jdbc, false, false, 1);
            assertThat(events.events).isEmpty();
            verifyNoInteractions(vectors);
            evidenceStore.verifyNoInteractions();

            tx.executeWithoutResult(status -> {
                assertThat(service.deleteConversationForUser(7L, "session-1")).isTrue();
                EntityManagerFactoryUtils.getTransactionalEntityManager(context.getBean(EntityManagerFactory.class)).flush();
                assertState(jdbc, true, true, 0);
                assertThat(events.events).isEmpty();
                verifyNoInteractions(vectors);
                evidenceStore.verifyNoInteractions();
            });
            assertState(jdbc, true, true, 0);
            assertThat(events.events).singleElement().satisfies(event -> {
                assertThat(event.sessionId()).isEqualTo("session-1");
                assertThat(event.isDeleted()).isTrue();
            });
            verify(vectors).deleteSession("session-1");
            evidenceStore.verify(() -> EvidenceSnapshotStore.deleteSession(new OwnerContext(7L, "3"), "session-1"));
            evidenceStore.verifyNoMoreInteractions();
        }
    }

    private static void assertState(JdbcTemplate jdbc, boolean conversationDeleted, boolean taskDeleted, int rows) {
        assertThat(jdbc.queryForObject("SELECT deleted FROM chat_conversations WHERE id='session-1'", Boolean.class))
                .isEqualTo(conversationDeleted);
        assertThat(jdbc.queryForObject("SELECT deleted FROM chat_tasks WHERE session_id='session-1'", Boolean.class))
                .isEqualTo(taskDeleted);
        for (String table : List.of("agent_invocation_approvals", "agent_invocation_standing", "agent_session_permissions")) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE session_id='session-1'", Integer.class))
                    .as(table).isEqualTo(rows);
        }
    }

    private static void seed(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO tenants(id,slug,name,enabled,daily_token_limit,daily_user_token_limit,created_at,updated_at)"
                + " VALUES(3,'test-tenant','Test tenant',TRUE,0,0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))");
        jdbc.execute("CREATE TABLE memory_subject_erasure(tenant_id VARCHAR(64),user_id BIGINT,subject_hash VARCHAR(64),"
                + "status VARCHAR(32),updated_at DATETIME(6),next_attempt_at DATETIME(6),attempts INT,"
                + "PRIMARY KEY(tenant_id,user_id))");
        for (String table : List.of("agent_invocation_approvals", "agent_invocation_standing")) {
            jdbc.execute("CREATE TABLE " + table + " (session_id VARCHAR(128) NOT NULL)");
            jdbc.update("INSERT INTO " + table + "(session_id) VALUES(?)", "session-1");
        }
        jdbc.update("INSERT INTO agent_session_permissions"
                + " (session_id,mode,plan_approved,confirm_policy,version,created_at,updated_at)"
                + " VALUES('session-1','DEFAULT',FALSE,'DANGEROUS',0,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))");
        jdbc.update("INSERT INTO users(id,username,password_hash,tenant_id,role,enabled,created_at,updated_at)"
                + " VALUES(7,'test-user','test-hash',3,'USER',TRUE,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))");
        jdbc.update("INSERT INTO chat_conversations(id,user_id,title,created_at,updated_at,deleted,version)"
                + " VALUES('session-1',7,'test',1,1,FALSE,0)");
        jdbc.update("INSERT INTO chat_tasks(user_id,session_id,question,deleted,created_at,updated_at)"
                + " VALUES(7,'session-1','test',FALSE,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = ChatConversationRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {ChatConversationRepository.class, ChatMessageRepository.class, ChatTaskRepository.class}))
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:conversation_tx_"
                    + UUID.randomUUID().toString().replace("-", "") + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setPackagesToScan("com.miniagent.config.entity");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop",
                    "hibernate.dialect", "org.hibernate.dialect.H2Dialect",
                    "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return factory;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory, DataSource dataSource) {
            JpaTransactionManager manager = new JpaTransactionManager(factory);
            manager.setDataSource(dataSource);
            return manager;
        }
        @Bean JdbcTemplate jdbcTemplate(DataSource dataSource) { return new JdbcTemplate(dataSource); }
        @Bean DbSharedAskPersistence approvals(JdbcTemplate jdbc, PlatformTransactionManager manager) {
            return new DbSharedAskPersistence(jdbc, manager);
        }
        @Bean DatabaseConversationStore conversationStore() { return new DatabaseConversationStore(); }
        @Bean ConversationService conversationService() { return new ConversationService(); }
        @Bean SessionHistoryVectorStore vectors() { return mock(SessionHistoryVectorStore.class); }
        @Bean EventCapture events() { return new EventCapture(); }
    }

    static class EventCapture {
        final List<SessionEvictedEvent> events = new ArrayList<>();
        @EventListener public void onEvent(SessionEvictedEvent event) { events.add(event); }
    }
}
