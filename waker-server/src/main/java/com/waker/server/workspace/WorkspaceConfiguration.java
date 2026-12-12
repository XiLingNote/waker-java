package com.waker.server.workspace;

import com.waker.knowledge.support.InMemoryProjectDocumentRepository;
import com.waker.knowledge.support.InMemoryProjectRepository;
import com.waker.storage.feedback.InMemoryRunFeedbackRepository;
import com.waker.storage.feedback.JdbcRunFeedbackRepository;
import com.waker.storage.feedback.RunFeedbackRepository;
import com.waker.storage.project.ProjectDocumentRepository;
import com.waker.storage.project.ProjectRepository;
import com.waker.storage.run.InMemoryRunRepository;
import com.waker.storage.run.JdbcRunRepository;
import com.waker.storage.run.RunRepository;
import com.waker.storage.share.InMemoryThreadShareRepository;
import com.waker.storage.share.JdbcThreadShareRepository;
import com.waker.storage.share.ThreadShareRepository;
import com.waker.storage.thread.ThreadMetaRepository;
import java.util.function.Supplier;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Registers S08 workspace repositories (shares, feedback) for JDBC when {@link JdbcTemplate} is present,
 * and thread-safe in-memory fallback repositories for standalone/no-database test profiles.
 */
@Configuration(proxyBeanMethods = false)
public class WorkspaceConfiguration {

    @Bean
    static BeanDefinitionRegistryPostProcessor workspaceRepositoryPostProcessor() {
        return new WorkspaceRepositoryPostProcessor();
    }

    private static final class WorkspaceRepositoryPostProcessor implements BeanDefinitionRegistryPostProcessor {

        @Override
        public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) throws BeansException {
            if (!(registry instanceof ConfigurableListableBeanFactory beanFactory)) {
                return;
            }
            boolean hasJdbcTemplate = beanFactory.getBeanNamesForType(JdbcTemplate.class, true, false).length > 0;
            if (hasJdbcTemplate) {
                registerIfMissing(
                        registry,
                        beanFactory,
                        "jdbcThreadShareRepository",
                        ThreadShareRepository.class,
                        JdbcThreadShareRepository.class,
                        () -> new JdbcThreadShareRepository(beanFactory.getBean(JdbcTemplate.class)));
                registerIfMissing(
                        registry,
                        beanFactory,
                        "jdbcRunFeedbackRepository",
                        RunFeedbackRepository.class,
                        JdbcRunFeedbackRepository.class,
                        () -> new JdbcRunFeedbackRepository(beanFactory.getBean(JdbcTemplate.class)));
                registerIfMissing(
                        registry,
                        beanFactory,
                        "jdbcRunRepository",
                        RunRepository.class,
                        JdbcRunRepository.class,
                        () -> new JdbcRunRepository(beanFactory.getBean(JdbcTemplate.class)));
            } else {
                registerIfMissing(
                        registry,
                        beanFactory,
                        "inMemoryThreadShareRepository",
                        ThreadShareRepository.class,
                        InMemoryThreadShareRepository.class,
                        InMemoryThreadShareRepository::new);
                registerIfMissing(
                        registry,
                        beanFactory,
                        "inMemoryRunFeedbackRepository",
                        RunFeedbackRepository.class,
                        InMemoryRunFeedbackRepository.class,
                        InMemoryRunFeedbackRepository::new);
                registerIfMissing(
                        registry,
                        beanFactory,
                        "inMemoryRunRepository",
                        RunRepository.class,
                        InMemoryRunRepository.class,
                        InMemoryRunRepository::new);
                registerIfMissing(
                        registry,
                        beanFactory,
                        "inMemoryThreadMetaRepository",
                        ThreadMetaRepository.class,
                        InMemoryThreadMetaRepository.class,
                        InMemoryThreadMetaRepository::new);
                registerIfMissing(
                        registry,
                        beanFactory,
                        "inMemoryProjectRepository",
                        ProjectRepository.class,
                        InMemoryProjectRepository.class,
                        InMemoryProjectRepository::new);
                registerIfMissing(
                        registry,
                        beanFactory,
                        "inMemoryProjectDocumentRepository",
                        ProjectDocumentRepository.class,
                        InMemoryProjectDocumentRepository.class,
                        InMemoryProjectDocumentRepository::new);
            }
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
            // Bean definitions already finalized in postProcessBeanDefinitionRegistry
        }

        private static <T> void registerIfMissing(
                BeanDefinitionRegistry registry,
                ConfigurableListableBeanFactory beanFactory,
                String beanName,
                Class<T> interfaceType,
                Class<? extends T> implType,
                Supplier<T> supplier) {
            if (beanFactory.getBeanNamesForType(interfaceType, true, false).length == 0) {
                RootBeanDefinition bd = new RootBeanDefinition(implType);
                bd.setInstanceSupplier(supplier);
                registry.registerBeanDefinition(beanName, bd);
            }
        }
    }
}
