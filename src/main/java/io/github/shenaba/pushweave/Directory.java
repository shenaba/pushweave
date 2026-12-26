package io.github.shenaba.pushweave;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.shenaba.pushweave.UserDirectory.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

@Component
public final class Directory {
    private final Map<String, Profile> profiles;
    private final String revision;

    Directory(UserDirectory source, ObjectMapper mapper) throws IOException, NoSuchAlgorithmException {
        profiles = Map.copyOf(source.load());
        // A stale subscriber must never route a broadcast to users outside the sender's snapshot.
        var snapshot = mapper.writeValueAsBytes(new TreeMap<>(profiles));
        revision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot));
        if (profiles.isEmpty() || profiles.keySet().stream().anyMatch(id -> !id.matches("[a-zA-Z0-9._@-]{1,128}"))) {
            throw new IllegalArgumentException("Use a non-empty directory with valid user IDs");
        }
    }

    public String revision() {
        return revision;
    }

    public Profile profile(String id) {
        return profiles.get(id);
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
