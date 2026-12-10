package org.ipro.telemetry.core;

import java.util.Set;
import org.ipro.telemetry.api.FieldAudit;
import org.ipro.telemetry.config.TelemetryAutoConfiguration;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class FieldAuditPolicyTest {
    @FieldAudit static class Annotated { }
    static class Whitelisted { }
    static class Other { }

    @Test @SuppressWarnings("unchecked")
    void readOnlyBeanUsesTheCurrentListenerPolicyWithoutDuplicatingConfiguration() throws Exception {
        var entities=FieldAuditBridge.class.getDeclaredField("entities");entities.setAccessible(true);
        var redacted=FieldAuditBridge.class.getDeclaredField("redactFields");redacted.setAccessible(true);
        var beforeEntities=(Set<String>)entities.get(null);var beforeRedacted=(Set<String>)redacted.get(null);
        try {
            var policy=new TelemetryAutoConfiguration(new org.ipro.telemetry.config.TelemetryProperties()).fieldAuditPolicy();
            FieldAuditBridge.configure(Set.of(" WHITELISTED "),Set.of());
            for(var type:Set.of(Annotated.class,Whitelisted.class,Other.class))
                assertThat(policy.captures(type)).isEqualTo(FieldAuditBridge.isAudited(type,type.getSimpleName()));
            assertThat(policy.captures(Annotated.class)).isTrue();assertThat(policy.captures(Whitelisted.class)).isTrue();
            assertThat(policy.captures(Other.class)).isFalse();assertThat(policy.captures(null)).isFalse();
            FieldAuditBridge.configure(Set.of(),Set.of());assertThat(policy.captures(Whitelisted.class)).isFalse();
        } finally {FieldAuditBridge.configure(beforeEntities,beforeRedacted);}
    }
}
