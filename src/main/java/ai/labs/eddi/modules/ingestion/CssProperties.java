/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Which CSS properties all current browsers know, for the condition of an
 * {@code @supports} block.
 */
final class CssProperties {

    private static final Set<String> STANDARD = Set.of(("all accent-color align-content align-items align-self animation "
            + "animation-delay animation-direction animation-duration animation-fill-mode animation-iteration-count animation-name "
            + "animation-play-state animation-timing-function appearance aspect-ratio backdrop-filter backface-visibility background "
            + "background-attachment background-blend-mode background-clip background-color background-image background-origin "
            + "background-position background-position-x background-position-y background-repeat background-size block-size border "
            + "border-block border-block-color border-block-end border-block-end-color border-block-end-style border-block-end-width "
            + "border-block-start border-block-start-color border-block-start-style border-block-start-width border-block-style "
            + "border-block-width border-bottom border-bottom-color border-bottom-left-radius border-bottom-right-radius "
            + "border-bottom-style border-bottom-width border-collapse border-color border-end-end-radius border-end-start-radius "
            + "border-image border-image-outset border-image-repeat border-image-slice border-image-source border-image-width "
            + "border-inline border-inline-color border-inline-end border-inline-end-color border-inline-end-style "
            + "border-inline-end-width border-inline-start border-inline-start-color border-inline-start-style "
            + "border-inline-start-width border-inline-style border-inline-width border-left border-left-color border-left-style "
            + "border-left-width border-radius border-right border-right-color border-right-style border-right-width border-spacing "
            + "border-start-end-radius border-start-start-radius border-style border-top border-top-color border-top-left-radius "
            + "border-top-right-radius border-top-style border-top-width border-width bottom box-shadow box-sizing break-after "
            + "break-before break-inside caption-side caret-color clear clip clip-path color color-scheme column-count column-fill "
            + "column-gap column-rule column-rule-color column-rule-style column-rule-width column-span column-width columns contain "
            + "container container-name container-type content counter-increment counter-reset counter-set cursor direction display "
            + "empty-cells filter flex flex-basis flex-direction flex-flow flex-grow flex-shrink flex-wrap float font font-family "
            + "font-feature-settings font-kerning font-optical-sizing font-palette font-size font-size-adjust font-stretch font-style "
            + "font-synthesis font-variant font-variant-alternates font-variant-caps font-variant-east-asian font-variant-ligatures "
            + "font-variant-numeric font-variation-settings font-weight gap grid grid-area grid-auto-columns grid-auto-flow "
            + "grid-auto-rows grid-column grid-column-end grid-column-gap grid-column-start grid-gap grid-row grid-row-end "
            + "grid-row-gap grid-row-start grid-template grid-template-areas grid-template-columns grid-template-rows height hyphens "
            + "image-orientation image-rendering inline-size inset inset-block inset-block-end inset-block-start inset-inline "
            + "inset-inline-end inset-inline-start isolation justify-content justify-items justify-self left letter-spacing "
            + "line-break line-height list-style list-style-image list-style-position list-style-type margin margin-block "
            + "margin-block-end margin-block-start margin-bottom margin-inline margin-inline-end margin-inline-start margin-left "
            + "margin-right margin-top mask mask-clip mask-composite mask-image mask-mode mask-origin mask-position mask-repeat "
            + "mask-size mask-type max-block-size max-height max-inline-size max-width min-block-size min-height min-inline-size "
            + "min-width mix-blend-mode object-fit object-position offset offset-distance offset-path offset-rotate opacity order "
            + "orphans outline outline-color outline-offset outline-style outline-width overflow overflow-wrap overflow-x overflow-y "
            + "overscroll-behavior overscroll-behavior-x overscroll-behavior-y padding padding-block padding-block-end "
            + "padding-block-start padding-bottom padding-inline padding-inline-end padding-inline-start padding-left padding-right "
            + "padding-top page-break-after page-break-before page-break-inside paint-order perspective perspective-origin "
            + "place-content place-items place-self pointer-events position print-color-adjust quotes resize right rotate row-gap "
            + "scale scroll-behavior scroll-margin scroll-padding scroll-snap-align scroll-snap-stop scroll-snap-type "
            + "shape-image-threshold shape-margin shape-outside tab-size table-layout text-align text-align-last "
            + "text-combine-upright text-decoration text-decoration-color text-decoration-line text-decoration-skip-ink "
            + "text-decoration-style text-decoration-thickness text-emphasis text-emphasis-color text-emphasis-position "
            + "text-emphasis-style text-indent text-orientation text-overflow text-rendering text-shadow text-transform "
            + "text-underline-offset text-underline-position top touch-action transform transform-box transform-origin "
            + "transform-style transition transition-delay transition-duration transition-property transition-timing-function "
            + "translate unicode-bidi user-select vertical-align visibility white-space widows width will-change word-break "
            + "word-spacing word-wrap writing-mode z-index zoom").split(" "));

    /** Known to some browsers only, or to new ones. */
    private static final Set<String> SOME = Set.of(("anchor-name anchor-scope animation-composition animation-range "
            + "animation-range-end animation-range-start animation-timeline baseline-shift caret caret-animation caret-shape "
            + "contain-intrinsic-block-size contain-intrinsic-height contain-intrinsic-inline-size contain-intrinsic-size "
            + "contain-intrinsic-width content-visibility corner-shape cx cy d dominant-baseline alignment-baseline clip-rule "
            + "color-interpolation color-interpolation-filters fill fill-opacity fill-rule field-sizing flood-color flood-opacity "
            + "font-language-override font-synthesis-position font-synthesis-small-caps font-synthesis-style font-synthesis-weight "
            + "font-variant-emoji font-variant-position font-width forced-color-adjust hanging-punctuation hyphenate-character "
            + "hyphenate-limit-chars image-resolution ime-mode initial-letter initial-letter-align interactivity interest-delay "
            + "interpolate-size item-flow item-tolerance lighting-color line-clamp margin-trim marker marker-end marker-mid "
            + "marker-start mask-border mask-border-source math-depth math-shift math-style object-view-box offset-anchor "
            + "offset-position overflow-anchor overflow-block overflow-clip-margin overflow-inline overlay overscroll-behavior-block "
            + "overscroll-behavior-inline page position-anchor position-area position-try position-try-fallbacks position-try-order "
            + "position-visibility r reading-flow reading-order row-rule rule ruby-align ruby-merge ruby-overhang ruby-position rx ry "
            + "scroll-initial-target scroll-marker-group scroll-target-group scroll-timeline scroll-timeline-axis "
            + "scroll-timeline-name scrollbar-color scrollbar-gutter scrollbar-width shape-rendering speak speak-as stop-color "
            + "stop-opacity stroke stroke-dasharray stroke-dashoffset stroke-linecap stroke-linejoin stroke-miterlimit "
            + "stroke-opacity stroke-width text-align-all text-anchor text-autospace text-box text-box-edge text-box-trim "
            + "text-group-align text-justify text-size-adjust text-spacing text-spacing-trim text-wrap text-wrap-mode text-wrap-style "
            + "timeline-scope transition-behavior vector-effect view-timeline view-timeline-axis view-timeline-inset "
            + "view-timeline-name view-transition-class view-transition-name white-space-collapse white-space-trim x y").split(" "));

    /** The parts of these families are too many to list. */
    private static final Pattern PARTS = Pattern
            .compile("(?:scroll-margin|scroll-padding)-(?:top|right|bottom|left|block|inline|(?:block|inline)-(?:start|end))");

    /** {@code -webkit-box} and the like, also inside a value. */
    private static final Pattern PREFIXED = Pattern.compile("(?:^|[ (,/])-[a-z]+-");

    /** Values of these vendors differ from browser to browser. */
    private static final Pattern VENDOR_ONLY = Pattern.compile("(?:^|[ (,/])-(?:ms|moz)-");

    private static final Pattern PLAUSIBLE = Pattern.compile("[-\\w .,%#()/+*\"'\\u0080-\\uFFFF]+");

    private CssProperties() {
    }

    /** Whether some browser may know the property. */
    static boolean isKnown(String property) {
        return STANDARD.contains(property) || SOME.contains(property) || property.equals("-webkit-text-fill-color");
    }

    /**
     * Whether browsers take the declaration, null when that differs or cannot be
     * told. A name nobody knows is taken by none.
     */
    static Boolean supported(String property, String value) {
        if (property.startsWith("--")) {
            return Boolean.TRUE;
        }
        boolean standard = STANDARD.contains(property) || PARTS.matcher(property).matches();
        if (!standard) {
            return property.isEmpty() || property.startsWith("-") || property.startsWith("mso-") || SOME.contains(property) ? null : Boolean.FALSE;
        }
        if (VENDOR_ONLY.matcher(value).find()) {
            return null;
        }
        Boolean valid = HiddenContentFilter.validValue(property, value);
        if (valid != null && (valid || !PREFIXED.matcher(value).find())) {
            return valid;
        }
        return PLAUSIBLE.matcher(value).matches() && !PREFIXED.matcher(value).find() ? Boolean.TRUE : null;
    }
}
