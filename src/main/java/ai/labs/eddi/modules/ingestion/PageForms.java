/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Tells a form that is part of a page's furniture (a search box, a login, a
 * newsletter sign-up) from one that holds the page: ASP.NET Web Forms, for
 * instance, puts the whole body into one.
 * <p>
 * Decided by what is in the form, not by its id or its action. It holds the
 * page when the page's main content or navigation is in it, or when it has more
 * text than the rest of the body and a good deal of it for each field to fill
 * in.
 */
final class PageForms {

    /**
     * Characters of text, blanks and labels not counted, that a form holding a page
     * has for each field: about two sentences. A login or a sign-up page has less.
     */
    private static final int MIN_TEXT_PER_FIELD = 150;

    /** What goes from a form that stays. Buttons go from every page. */
    private static final Set<String> CONTROLS = Set.of("input", "select", "textarea", "datalist");

    /** Types of {@code input} nobody writes in. */
    private static final Set<String> NOT_A_FIELD = Set.of("hidden", "submit", "button", "image", "reset", "checkbox", "radio");

    private PageForms() {
    }

    /**
     * What to remove because of forms: those that do not hold the page, and of one
     * that does, its controls and, if it is all of the body, the page header.
     *
     * @param noise
     *            elements that are removed anyway; their text does not count
     */
    static List<Element> removable(Element body, Collection<Element> noise) {
        if (body == null || body.selectFirst("form") == null) {
            return List.of();
        }
        Scan scan = new Scan(noise);
        NodeTraversor.traverse(scan, body);
        // Inner forms stand behind outer ones. One that stays needs its outer form, and
        // one that goes says nothing about it.
        long pageText = scan.text;
        for (Form form : scan.forms.reversed()) {
            form.holdsPage |= form.text > pageText - form.text && form.text >= (long) form.fields * MIN_TEXT_PER_FIELD;
            if (form.outer == null) {
                continue;
            }
            if (form.holdsPage) {
                form.outer.holdsPage = true;
            } else {
                pageText -= form.text;
                // Every enclosing form counted them, not only the next one.
                for (Form outer = form.outer; outer != null; outer = outer.outer) {
                    outer.text -= form.text;
                    outer.fields -= form.fields;
                }
            }
        }
        List<Element> removable = new ArrayList<>();
        for (Form form : scan.forms) {
            if (!form.holdsPage) {
                removable.add(form.element);
                continue;
            }
            removable.addAll(form.controls);
            if (form.element.parent() == body) {
                form.element.children().stream().filter(child -> child.nameIs("header")).forEach(removable::add);
            }
        }
        return removable;
    }

    private static boolean isLandmark(Element element) {
        return switch (element.normalName()) {
            case "main", "article", "nav" -> true;
            default -> switch (element.attr("role")) {
                case "main", "navigation" -> true;
                default -> false;
            };
        };
    }

    private static final class Form {
        private final Element element;
        private final Form outer;
        private final List<Element> controls = new ArrayList<>();
        private long text;
        private int fields;
        private boolean holdsPage;

        private Form(Element element, Form outer) {
            this.element = element;
            this.outer = outer;
        }
    }

    /** One pass over the body: what is in each form, and how much text in all. */
    private static final class Scan implements NodeVisitor {
        private final Set<Element> noise = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Form> forms = new ArrayList<>();
        private final Deque<Form> open = new ArrayDeque<>();
        private long text;
        /** Open elements whose text is not the page's: noise, controls, labels. */
        private int skipped;
        /** Open elements that are noise: a control in one is not a field. */
        private int noiseDepth;

        private Scan(Collection<Element> noise) {
            this.noise.addAll(noise);
        }

        private boolean isSkipped(Element element) {
            return CONTROLS.contains(element.normalName()) || element.nameIs("label") || element.nameIs("legend") || noise.contains(element);
        }

        @Override
        public void head(Node node, int depth) {
            if (node instanceof TextNode textNode) {
                if (skipped == 0) {
                    long length = textNode.getWholeText().chars().filter(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c)).count();
                    text += length;
                    if (!open.isEmpty()) {
                        open.peek().text += length;
                    }
                }
                return;
            }
            if (!(node instanceof Element element)) {
                return;
            }
            if (noise.contains(element)) {
                noiseDepth++;
            }
            if (!open.isEmpty()) {
                Form form = open.peek();
                form.holdsPage |= isLandmark(element);
                if (CONTROLS.contains(element.normalName())) {
                    form.controls.add(element);
                    if (noiseDepth == 0 && !element.nameIs("datalist")
                            && !(element.nameIs("input") && NOT_A_FIELD.contains(element.attr("type").toLowerCase(Locale.ROOT)))) {
                        form.fields++;
                    }
                }
            }
            if (element.nameIs("form")) {
                Form form = new Form(element, open.peek());
                form.holdsPage = isLandmark(element);
                forms.add(form);
                open.push(form);
            }
            if (isSkipped(element)) {
                skipped++;
            }
        }

        @Override
        public void tail(Node node, int depth) {
            if (!(node instanceof Element element)) {
                return;
            }
            if (noise.contains(element)) {
                noiseDepth--;
            }
            if (isSkipped(element)) {
                skipped--;
            }
            if (element.nameIs("form")) {
                Form form = open.pop();
                if (form.outer != null) {
                    form.outer.text += form.text;
                    form.outer.fields += form.fields;
                }
            }
        }
    }
}
