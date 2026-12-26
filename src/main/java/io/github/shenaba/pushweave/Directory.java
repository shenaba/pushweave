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
