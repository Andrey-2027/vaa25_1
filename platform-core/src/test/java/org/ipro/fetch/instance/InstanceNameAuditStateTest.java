package org.ipro.fetch.instance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.ipro.metadata.MetadataResolver;
import org.ipro.telemetry.api.DeclaredNameSource;
import org.ipro.telemetry.core.DeclaredNameBridge;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class InstanceNameAuditStateTest {
    @Test void rendersDeclaredPathsFromCapturedMapsWithoutEntityGetters() {
        var resolver=new InstanceNameResolver(List.of(Item.class),mock(MetadataResolver.class));
        assertThat(resolver.declaredName(Item.class,Map.of("code","C1","relation",Map.of("title","Историческое имя"))))
                .isEqualTo("C1 Историческое имя");
        assertThat(resolver.declaredName(Item.class,Map.of("code","C1"))).isEqualTo("C1");
        assertThat(resolver.declaredName(String.class,Map.of())).isNull();
    }
    @Test @SuppressWarnings("unchecked") void installerProvidesStateVariantAndUnregistersItsOwnSource() {
        var resolver=new InstanceNameResolver(List.of(Item.class),mock(MetadataResolver.class));
        ObjectProvider<InstanceNameProvider> providers=mock(ObjectProvider.class);
        when(providers.stream()).thenReturn(Stream.empty());
        var installer=new InstanceNameBridgeInstaller(resolver,providers);int before=DeclaredNameBridge.installedCount();
        try {
            installer.afterPropertiesSet();
            assertThat(DeclaredNameBridge.declaredName(Item.class,Map.of("code","C2","relation",Map.of("title","Снимок")))).isEqualTo("C2 Снимок");
        } finally {installer.destroy();}
        assertThat(DeclaredNameBridge.installedCount()).isEqualTo(before);
    }
    @Test void oldLambdaSourceRemainsCompatibleAndIsNotCalledForCapturedState() {
        DeclaredNameSource source=value->{throw new AssertionError("entity getter path");};
        assertThat(source.declaredName(Item.class,Map.of("code","C"))).isNull();
    }
    @InstanceName({"code","relation.title"})
    static class Item {String code;Relation relation;public String getDisplayName(){throw new AssertionError("must not be called");}}
    static class Relation {String title;}
}
