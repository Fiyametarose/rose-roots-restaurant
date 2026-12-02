package com.roseroots.server.catalog;

import java.security.Principal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@RestController
@Profile("catalog")
class CatalogTranslations {
    enum Target { CATEGORY, DISH }
    record Translation(Target targetType, UUID targetId, String locale, String name, String description,
                       Map<String, String> content, long version) {}
    record Published(List<Translation> translations) {}
    record Edit(Target targetType, UUID targetId, String locale, String name, String description,
                Map<String, String> content, Long expectedVersion) {}

    private final CatalogService catalog;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    CatalogTranslations(CatalogService catalog, JdbcClient jdbc, JsonMapper json) {
        this.catalog = catalog;
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping("/api/v1/menu-translations")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Published> published() {
        var menu = catalog.snapshot(true);
        var dishes = menu.items().stream().map(CatalogData.Dish::id).collect(Collectors.toSet());
        var categories = menu.categories().stream().map(CatalogData.Category::id).collect(Collectors.toSet());
        var visible = list().stream().filter(row -> (row.targetType() == Target.DISH ? dishes : categories).contains(row.targetId())).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(new Published(visible));
    }

    @GetMapping("/api/v1/admin/translations")
    ResponseEntity<List<Translation>> management() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(list());
    }

    @PatchMapping("/api/v1/admin/translations")
    @Transactional
    public ResponseEntity<Translation> save(@RequestBody Edit edit, Principal manager) {
        if (edit.targetType() == null || edit.targetId() == null || !java.util.Set.of("am", "ar", "sw").contains(java.util.Objects.toString(edit.locale(), ""))
                || edit.expectedVersion() == null || edit.expectedVersion() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a catalog entry, language and current version.");
        }
        String name = clean(edit.name(), 120);
        String description = clean(edit.description(), 1500);
        if (edit.targetType() == Target.CATEGORY && !description.isEmpty()) throw badText();
        var menu = catalog.snapshot(false);
        var dish = edit.targetType() == Target.DISH
                ? menu.items().stream().filter(row -> row.id().equals(edit.targetId())).findFirst().orElse(null) : null;
        boolean categoryExists = edit.targetType() == Target.CATEGORY
                && menu.categories().stream().anyMatch(row -> row.id().equals(edit.targetId()));
        if (dish == null && !categoryExists) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Catalog entry unavailable.");
        }
        Map<String, String> currentContent = edit.content() == null && edit.expectedVersion() > 0
                ? readContent(edit.targetType(), edit.targetId(), edit.locale()) : Map.of();
        Map<String, String> content = edit.content() == null ? currentContent : cleanContent(edit.content());
        validateContent(edit.targetType(), dish, content);
        String encodedContent = edit.content() == null ? null : json.writeValueAsString(content);
        String auditContent = json.writeValueAsString(content);
        var statement = edit.expectedVersion() == 0 ? jdbc.sql("""
                INSERT INTO catalog_translation(target_type,target_id,locale,name,description,content)
                VALUES (:type,:id,:locale,:name,:description,COALESCE(CAST(:content AS jsonb),'{}'::jsonb))
                ON CONFLICT DO NOTHING RETURNING version
                """) : jdbc.sql("""
                UPDATE catalog_translation SET name=:name,description=:description,
                    content=COALESCE(CAST(:content AS jsonb),content),version=version+1
                WHERE target_type=:type AND target_id=:id AND locale=:locale AND version=:expected RETURNING version
                """).param("expected", edit.expectedVersion());
        var version = statement.param("type", edit.targetType().name()).param("id", edit.targetId()).param("locale", edit.locale())
                .param("name", name).param("description", description).param("content", encodedContent).query(Long.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Reload the latest translation before saving."));
        jdbc.sql("""
                INSERT INTO catalog_translation_audit(
                    target_type,target_id,locale,version,manager_username,name,description,content)
                VALUES (:type,:id,:locale,:version,:actor,:name,:description,CAST(:content AS jsonb))
                """).param("type", edit.targetType().name()).param("id", edit.targetId()).param("locale", edit.locale())
                .param("version", version).param("actor", manager.getName()).param("name", name)
                .param("description", description).param("content", auditContent).update();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Translation(edit.targetType(), edit.targetId(),
                edit.locale(), name, description, content, version));
    }

    private List<Translation> list() {
        return jdbc.sql("SELECT * FROM catalog_translation ORDER BY target_type,target_id,locale")
                .query((row, index) -> new Translation(Target.valueOf(row.getString("target_type")), row.getObject("target_id", UUID.class),
                        row.getString("locale"), row.getString("name"), row.getString("description"),
                        readContent(row.getString("content")), row.getLong("version"))).list();
    }

    private Map<String, String> readContent(Target type, UUID id, String locale) {
        return jdbc.sql("""
                SELECT content::text FROM catalog_translation
                WHERE target_type=:type AND target_id=:id AND locale=:locale
                """).param("type", type.name()).param("id", id).param("locale", locale).query(String.class).optional()
                .map(this::readContent).orElse(Map.of());
    }

    private Map<String, String> readContent(String value) {
        return json.readValue(value, new TypeReference<Map<String, String>>() {});
    }

    private static Map<String, String> cleanContent(Map<String, String> content) {
        var cleaned = new java.util.LinkedHashMap<String, String>();
        content.forEach((key, value) -> {
            if (key == null || value == null || value.length() > 500
                    || value.chars().anyMatch(Character::isISOControl)) {
                throw badText();
            }
            cleaned.put(key, value.strip());
        });
        return Map.copyOf(cleaned);
    }

    private static void validateContent(Target type, CatalogData.Dish dish, Map<String, String> content) {
        if (type == Target.CATEGORY) {
            if (!content.isEmpty()) throw badText();
            return;
        }
        var allowed = new HashSet<String>();
        dish.ingredients().forEach(value -> allowed.add("ingredient/" + value));
        for (var group : dish.customizationGroups()) {
            allowed.add("customization/" + group.id());
            group.choices().forEach(choice ->
                    allowed.add("choice/" + group.id() + "/" + choice.id()));
        }
        if (!allowed.containsAll(content.keySet())) throw badText();
    }

    private static String clean(String value, int max) {
        if (value == null || value.length() > max || value.chars().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r')) {
            throw badText();
        }
        return value.strip();
    }

    private static ResponseStatusException badText() { return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid translation text."); }
}
