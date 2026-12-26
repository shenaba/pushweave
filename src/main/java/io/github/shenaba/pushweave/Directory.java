package io.github.shenaba.pushweave;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.TreeSet;

@Component
final class Directory {
    record Profile(String companyId, String deptId, Set<String> postIds, Set<String> roleIds, Set<String> permissions) {}

    private final Map<String, Profile> profiles;

    Directory(Settings settings, ResourceLoader loader, ObjectMapper mapper) throws IOException {
        try (var stream = loader.getResource(settings.directory()).getInputStream()) {
            profiles = Map.copyOf(mapper.readValue(stream, new TypeReference<Map<String, Profile>>() {}));
        }
        if (profiles.isEmpty() || profiles.keySet().stream().anyMatch(id -> !id.matches("[a-zA-Z0-9._@-]{1,128}"))) {
            throw new IllegalArgumentException("Use a non-empty directory with valid user IDs");
        }
    }

    Set<String> users() {
        return profiles.keySet();
    }

    // Expose selectable values without publishing individual profiles.
    Map<String, Set<String>> options() {
        Map<String, Set<String>> values = Map.of(
                "users", new TreeSet<>(profiles.keySet()),
                "companyId", new TreeSet<>(), "deptIds", new TreeSet<>(),
                "postIds", new TreeSet<>(), "roleIds", new TreeSet<>(), "permissions", new TreeSet<>());
        for (Profile profile : profiles.values()) {
            add(values.get("companyId"), Collections.singleton(profile.companyId()));
            add(values.get("deptIds"), Collections.singleton(profile.deptId()));
            add(values.get("postIds"), profile.postIds());
            add(values.get("roleIds"), profile.roleIds());
            add(values.get("permissions"), profile.permissions());
        }
        return values;
    }

    private static void add(Set<String> options, Set<String> ids) {
        if (ids != null) {
            ids.stream().filter(Objects::nonNull).filter(id -> !id.isBlank()).forEach(options::add);
        }
    }

    boolean contains(String user) {
        return user != null && profiles.containsKey(user);
    }

    List<String> select(PushRequest request) {
        var candidates = request.users().isEmpty() ? profiles.keySet() : request.users();
        return candidates.stream()
                .filter(id -> request.matches(id, profiles.get(id)))
                .sorted().toList();
    }

    static boolean intersects(Set<String> filter, Set<String> attributes) {
        return filter.isEmpty() || (attributes != null && !Collections.disjoint(filter, attributes));
    }
}
