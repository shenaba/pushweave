package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ServiceConfigurationTest {
    @Test
    void customBeansReplaceBothDefaultsWithoutAFileOrSigningKey() {
        Authentication provider = mock(Authentication.class);
        UserDirectory source = () -> Map.of("author", new UserDirectory.Profile(
                "public", "studio", Set.of("editor"), Set.of(), Set.of()));
        new ApplicationContextRunner()
                .withUserConfiguration(ServiceConfiguration.class, Directory.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean("customDirectory", UserDirectory.class, () -> source)
                .withBean("customAuth", Authentication.class, () -> provider)
                .run(context -> {
                    assertThat(context.getBean(Authentication.class)).isSameAs(provider);
                    var directory = context.getBean(Directory.class);
                    assertThat(directory.users()).containsExactly("author");
                    assertThat(directory.profile("author").postIds()).containsExactly("editor");
                });
    }
}
