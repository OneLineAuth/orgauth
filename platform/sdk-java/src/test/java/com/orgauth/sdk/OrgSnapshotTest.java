package com.orgauth.sdk;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrgSnapshotTest {

    @Test
    void expandsUnderPathToSubtreeIds() {
        OrgSnapshot snapshot = OrgSnapshot.builder("ADMIN")
                .node("A", null)
                .node("B", "A")
                .node("C", "B")
                .node("D", "A")
                .build();

        assertTrue(snapshot.subtreeIds("A").containsAll(List.of("A", "B", "C", "D")));
        assertEquals(List.of("B", "C"), snapshot.subtreeIds("A.B"));
        assertEquals(List.of("C"), snapshot.subtreeIds("A.B.C"));
        assertTrue(snapshot.subtreeIds("X").isEmpty());
    }

    @Test
    void rowFilterExpanderUsesOrgSnapshot() {
        OrgSnapshot snapshot = OrgSnapshot.builder("ADMIN")
                .node("A", null)
                .node("B", "A")
                .node("C", "B")
                .build();

        var expanded = snapshot.expander().expand(
                new CheckResult.RowFilter("org_path", "UNDER", "A.B"));
        assertTrue(expanded.isPresent());
        assertEquals(List.of("B", "C"), expanded.get());
    }
}
