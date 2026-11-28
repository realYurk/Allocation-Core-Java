package io.allocation.spring;

import io.allocation.kernel.service.AllocationTemplate;
import io.allocation.kernel.service.TenantProvider;
import io.allocation.spring.web.AllocationController;
import io.allocation.spring.web.AllocationExceptionHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * The REST binding, registered the way an autoconfigured starter has to register it.
 *
 * <p>Neither class below is found by component scanning, and that is deliberate: a starter's package is
 * not on the host's scan path, so any class that assumes it is exists only in the author's test. Both are
 * declared as beans here instead, which also makes the whole surface replaceable — a host that wants an
 * extra audit endpoint subclasses {@link AllocationController} and declares its own bean of that type.
 *
 * <p>The web layer requires explicit opt-in in a servlet application.
 */
@AutoConfiguration(after = AllocationAutoConfiguration.class)
@ConditionalOnClass(name = "org.springframework.web.bind.annotation.RestController")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "allocation.web", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(AllocationProperties.class)
public class AllocationWebConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public AllocationController allocationController(AllocationTemplate template,
                                                     AllocationProperties properties,
                                                     ObjectProvider<AllocationAuthorizer> authorizers,
                                                     ObjectProvider<AllocationDatasetResolver> datasets,
                                                     ObjectProvider<TenantProvider> tenants) {
        AllocationProperties.Web web = properties.getWeb();
        AllocationAuthorizer authorizer = authorizers.getIfAvailable();
        if (authorizer == null && !web.isAllowUnauthenticated()) {
            throw new IllegalStateException("allocation.web.enabled requires an AllocationAuthorizer");
        }

        AllocationDatasetResolver resolver = datasets.getIfAvailable();
        if (resolver == null) {
            if ((!web.getCsvSources().isEmpty() || !web.getCsvReferences().isEmpty())
                    && tenants.stream().findAny().isPresent()) {
                throw new IllegalStateException("CSV datasets in a tenant-scoped application require an "
                        + "AllocationDatasetResolver");
            }
            resolver = web.registeredDatasets();
        }
        AllocationTemplate requestEngine = template instanceof AuthorizingAllocationTemplate wrapped
                ? wrapped.delegateWhenGuardedBy(authorizer) : template;
        return new AllocationController(requestEngine, properties, resolver,
                authorizer == null ? AllocationAuthorizer.permitAll() : authorizer);
    }

    /**
     * Registering an advice as a bean is enough: Spring's exception resolver collects
     * {@code @ControllerAdvice} beans from the context, whether they were scanned or declared.
     */
    @Bean
    @ConditionalOnMissingBean
    public AllocationExceptionHandler allocationExceptionHandler() {
        return new AllocationExceptionHandler();
    }
}
