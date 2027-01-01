/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Work on a jsoup document that touches many of its nodes at once. */
public final class HtmlNodes {

    private HtmlNodes() {
    }

    /**
     * Removes every node of {@code nodes} from its parent, with the result of
     * calling {@link Node#remove()} on each.
     * <p>
     * That call goes through the parent's list of children each time. Here a parent
     * that loses several children gets its list written anew, once, so the time is
     * proportional to the children of the parents involved.
     */
    public static void removeAll(Collection<? extends Node> nodes) {
        Map<Element, Set<Node>> byParent = new IdentityHashMap<>();
        for (Node node : nodes) {
            if (node.parent() instanceof Element parent) {
                byParent.computeIfAbsent(parent, p -> Collections.newSetFromMap(new IdentityHashMap<>())).add(node);
            }
        }
        byParent.forEach(HtmlNodes::removeChildren);
    }

    private static void removeChildren(Element parent, Set<Node> children) {
        if (children.size() == 1) {
            children.iterator().next().remove();
            return;
        }
        List<Node> kept = new ArrayList<>(parent.childNodeSize() - children.size());
        for (Node child : parent.childNodes()) {
            if (!children.contains(child)) {
                kept.add(child);
            }
        }
        parent.empty();
        parent.appendChildren(kept);
    }
}
