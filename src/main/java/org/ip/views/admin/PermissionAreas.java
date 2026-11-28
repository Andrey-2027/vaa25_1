package org.ip.views.admin;

import java.util.*;
import org.ip.application.access.*;

/** Presentation contexts only: selecting an area never changes a grant address. */
public final class PermissionAreas {
    public static final String COMMON = "common";
    public static final String ALL = "all";
    public static final String UNASSIGNED = "unassigned";
    public record Area(String id, String title, Set<String> rowIds) {
        public Area { rowIds = Set.copyOf(rowIds); }
        @Override public String toString() { return title; }
    }
    private final List<Area> areas;
    private final PermissionCatalog catalog;
    public PermissionAreas(PermissionCatalog catalog) {
        this.catalog = catalog;
        var groups = new LinkedHashMap<String, PermissionCatalog.Group>();
        catalog.groups().forEach(group -> groups.put(group.id(), group));
        var members = new LinkedHashMap<String, Set<String>>();
        members.put(COMMON, new LinkedHashSet<>());
        members.put(UNASSIGNED, new LinkedHashSet<>());
        catalog.groups().stream().filter(group -> group.subsystemMarker() != null)
            .forEach(group -> members.put(group.id(), new LinkedHashSet<>()));
        catalog.rows().forEach(row -> {
            String id = row.groupId(); var visited = new HashSet<String>();
            while (id != null && !members.containsKey(id)) {
                if (!visited.add(id)) throw new IllegalStateException("Cyclic area hierarchy");
                var group = groups.get(id); id = group == null ? null : group.parentId();
            }
            if (id == null) {
                var group = groups.get(row.groupId());
                id = group != null && group.common() ? COMMON : UNASSIGNED;
            }
            members.get(id).add(row.id());
        });
        var result = new ArrayList<Area>();
        members.forEach((id, rows) -> {
            if (!rows.isEmpty() || id.equals(COMMON)) result.add(new Area(id,
                id.equals(COMMON) ? "Общие права" : id.equals(UNASSIGNED) ? "Без области" : groups.get(id).title(), rows));
        });
        areas = List.copyOf(result);
    }
    public List<Area> all() { return areas; }
    public List<Area> choices() {
        var result = new ArrayList<Area>(); result.add(get(ALL)); result.addAll(areas); return List.copyOf(result);
    }
    public Area get(String id) {
        if (ALL.equals(id)) return new Area(ALL, "Все области", catalog.rows().map(PermissionObjectRow::id).collect(java.util.stream.Collectors.toSet()));
        return areas.stream().filter(area -> area.id().equals(id)).findFirst().orElseThrow();
    }
    public Area areaOf(String rowId) { return areas.stream().filter(area -> area.rowIds().contains(rowId)).findFirst().orElseThrow(); }
    public List<PermissionCatalog.Scope> scopes(Area area) {
        if (area.id().equals(ALL)) return catalog.scopes();
        return catalog.scopes().stream().filter(scope -> scope.affectedObjectIds().stream().anyMatch(area.rowIds()::contains)
            || catalog.rows().filter(row -> area.rowIds().contains(row.id())).anyMatch(row -> row.scopeIds().contains(scope.id()))
            || (area.id().equals(COMMON) && scope.affectedObjectIds().isEmpty())).toList();
    }
    public List<Area> areasFor(PermissionCatalog.Scope scope) {
        return areas.stream().filter(area -> scopes(area).contains(scope)).toList();
    }
}
