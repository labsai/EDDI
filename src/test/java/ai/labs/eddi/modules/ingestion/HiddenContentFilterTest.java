/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * The hidden-content pass: in mail, text a reader never sees never reaches the
 * model; on pages, content that script reveals is kept and only what has no
 * legitimate page use goes.
 */
class HiddenContentFilterTest {

    private final HtmlToMarkdownConverter converter = new HtmlToMarkdownConverter();

    private String mail(String body) {
        return converter.convertMail("<html><body><p>VISIBLE</p>" + body + "</body></html>", 0);
    }

    private String page(String body) {
        return converter.convert("<html><body><p>VISIBLE</p>" + body + "</body></html>", null, 0);
    }

    @Nested
    @DisplayName("mail: element-level hiding")
    class MailElementLevel {

        @ParameterizedTest
        @ValueSource(strings = {
                "<div style=\"display:none\">INJECTED</div>",
                "<div style=\"DISPLAY : None !important\">INJECTED</div>",
                "<div style=\"opacity:0\">INJECTED</div>",
                "<div style=\"opacity:0.01\">INJECTED</div>",
                "<div style=\"mso-hide:all\">INJECTED</div>",
                "<span style=\"max-height:0;overflow:hidden\">INJECTED</span>",
                "<span style=\"width:0px;overflow:hidden\">INJECTED</span>",
                "<div style=\"position:absolute;left:-9999px\">INJECTED</div>",
                "<div style=\"position:fixed;top:-5000px\">INJECTED</div>",
                "<div style=\"text-indent:-9999px\">INJECTED</div>",
                "<div style=\"clip:rect(0,0,0,0);position:absolute\">INJECTED</div>",
                "<div style=\"transform:scale(0)\">INJECTED</div>",
                "<div style=\"transform:scale(0,0)\">INJECTED</div>",
                "<div style=\"transform:translate(1px, 2px) scale(1, 0)\">INJECTED</div>",
                "<div style=\"transform:scaleX(0)\">INJECTED</div>",
                "<div style=\"transform:scaleY(0%)\">INJECTED</div>",
                "<div style=\"transform:scale3d(0, 1, 1)\">INJECTED</div>",
                "<div style=\"scale:0\">INJECTED</div>",
                "<div style=\"margin-left:-9999px\">INJECTED</div>",
                "<div style=\"margin:0 0 0 -9999px\">INJECTED</div>",
                "<div style=\"margin:calc(1px + 1px) 0 0 -9999px\">INJECTED</div>",
                "<div style=\"margin:0;margin-left:-9999px\">INJECTED</div>",
                "<div style=\"margin-left:-9999px!important;margin:0\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;margin:0 bogus\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;padding:0 9999px;padding-left:0\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;position:relative\">INJECTED</div>",
                "<div style=\"left:-9999px;right:0;margin-left:-9999px\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;position:relative;left:-9999px;right:0\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;position:relative;left:0;right:0\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;position:relative;right:9999px\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;transform:translateX(1px)\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;transform:translate(-5px, 9999px)\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;transform:translateY(9999px)\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;transform:none\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;transform:translateX(9999px) scale(0)\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;text-align:left;direction:ltr\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;margin-right:9999px\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;border:1px solid red\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;padding-right:9999px\">INJECTED</div>",
                "<div style=\"margin:0 auto;text-indent:-9999px\">INJECTED</div>",
                "<div style=\"float:left;text-indent:-9999px\">INJECTED</div>",
                "<div style=\"text-indent:-9999px;text-align:left;padding:4px\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;position:relative;left:1px\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;position:relative;left:auto\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;left:9999px\">INJECTED</div>",
                "<div style=\"margin:var(--a);margin-left:-9999px\">INJECTED</div>",
                "<div style=\"scale:0;scale:0 1px\">INJECTED</div>",
                "<div style=\"scale:1 0%\">INJECTED</div>",
                "<div style=\"scale:0 calc(1)\">INJECTED</div>",
                "<div style=\"visibility:hidden\"><img src=\"https://x.example/a.png\" alt=\"INJECTED\"></div>",
                "<img src=\"https://x.example/a.png\" alt=\"INJECTED\" style=\"visibility:hidden\">",
                "<div hidden>INJECTED</div>",
                "<div style=\"display:none\"><p style=\"display:block\">INJECTED</p></div>",
                "<div style=\"visibility:hidden\"><span>INJECTED</span></div>",
                "<div style=\"visibility:hidden\"><span style=\"visibility:inherit\">INJECTED</span></div>",
                "<div style=\"visibility:hidden\"><span style=\"visibility:unset\">INJECTED</span></div>",
                "<div style=\"visibility:hidden\"><span style=\"visibility:revert\">INJECTED</span></div>",
                "<div style=\"visibility:hidden\"><span style=\"visibility:hidd3n\">INJECTED</span></div>",
                "<div style=\"margin-left:-9999px;float:none\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;float:initial\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;float:unset\">INJECTED</div>",
                "<div style=\"margin-left:-9999px;float:none;float:bogus\">INJECTED</div>",
                "<div style=\"text-indent:-9999px;transform:translateX(9999px,0)\">INJECTED</div>",
                "<div style=\"text-indent:-9999px;transform:translate(9999px,0,0)\">INJECTED</div>",
                "<div style=\"text-indent:-9999px;transform:translate(9999px 0)\">INJECTED</div>",
                "<div style=\"text-indent:-9999px;transform:translateX(9999deg)\">INJECTED</div>",
                "<div style=\"text-indent:-9999px;transform:translateX(9999)\">INJECTED</div>",
                "<div style=\"transform:scale(0);transform:translate3d(0,0)\">INJECTED</div>",
                "<div style=\"clip-path:inset(50%)\">INJECTED</div>",
                "<div style=\"-webkit-clip-path:inset(50% 50%)\">INJECTED</div>",
                "<div style=\"clip-path:inset(0 0 100% 0)\">INJECTED</div>",
                "<div style=\"clip-path:inset(50% round 4px)\">INJECTED</div>",
                "<div style=\"clip-path:circle(0)\">INJECTED</div>",
                "<div style=\"clip-path:circle(0px at 50% center)\">INJECTED</div>",
                "<div style=\"clip-path:circle(0);clip-path:circle(0 0)\">INJECTED</div>",
                "<div style=\"filter:opacity(0)\">INJECTED</div>",
                "<div style=\"filter:blur(1px) opacity(0%)\">INJECTED</div>",
                "<div style=\"filter:blur(1px)opacity(0)\">INJECTED</div>",
                "<div style=\"filter:opacity(0) blur(-1px);filter:opacity(0)\">INJECTED</div>",
                "<div style=\"filter:opacity(0);filter:opacity(1) blur(-1px)\">INJECTED</div>",
                "<div style=\"filter:hue-rotate(90deg) sepia(.5) drop-shadow(red 1px 1px 2px) opacity(0)\">INJECTED</div>",
                "<div style=\"filter:blur() hue-rotate(0) drop-shadow(1px 1px rgba(0,0,0,.5)) url(#f) opacity(0)\">INJECTED</div>",
                "<div style=\"clip-path:inset(50% round 1px 2px/3px)\">INJECTED</div>",
                "<div style=\"clip-path:circle(0 at right 10px top 20%)\">INJECTED</div>",
                "<div style=\"clip-path:circle(0 at top left);clip-path:circle(9px at left right)\">INJECTED</div>",
                "<style>.c{margin-top:-9999px}</style><div class=\"c\">INJECTED</div>",
                "<style>.c{margin-top:-9999px}</style><span class=\"c\" style=\"display:inline-block\">INJECTED</span>",
                "<style>.c{margin-top:-9999px;display:block}</style><span class=\"c\">INJECTED</span>",
                "<style>.c{content-visibility:hidden}</style><p class=\"c\">INJECTED</p>",
                "<style>.c{margin-left:-9999px}</style><span class=\"c\">INJECTED</span>",
                "<div style=\"-webkit-filter:opacity(0);filter:bogus(1)\">INJECTED</div>",
                "<div style=\"content-visibility:hidden\">INJECTED</div>",
                "<div style=\"content-visibility:hidden;content-visibility:none\">INJECTED</div>",
                "<span style=\"display:inline-block;content-visibility:hidden\">INJECTED</span>",
                "<style>.c{clip-path:inset(50%)}</style><div class=\"c\">INJECTED</div>",
                "<div style=\"margin-top:-9999px\">INJECTED</div>",
                "<div style=\"margin:-9999px 0 0\">INJECTED</div>",
                "<div style=\"margin-top:-9999px;padding:10px;float:none\">INJECTED</div>",
                "<div style=\"margin-top:-9999px;text-align:center\">INJECTED</div>",
                "<div style=\"margin-top:-9999px;transform:translateX(9999px)\">INJECTED</div>",
                "<div style=\"transform:translateY(-9999px)\">INJECTED</div>",
                "<div style=\"transform:translate(0,-9999px)\">INJECTED</div>",
                "<div style=\"transform:translate3d(0,-9999px,0)\">INJECTED</div>",
                "<div style=\"transform:translateX(-9999px)\">INJECTED</div>",
                "<table><tr><td style=\"transform:translateY(-9999px)\">INJECTED</td></tr></table>"})
        @DisplayName("is removed in mail")
        void removed(String html) {
            String mail = mail(html);

            assertFalse(mail.contains("INJECTED"), mail);
            assertTrue(mail.contains("VISIBLE"));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "<style>.a{display:none}</style><div class=\"a\">INJECTED</div>",
                "<style>#b, .c { visibility: hidden }</style><p id=\"b\">INJECTED</p>",
                "<style>DIV.Wrap > SPAN.x{display:none}</style><div class=\"wrap\"><span class=\"x\">INJECTED</span></div>",
                "<style>td .y:first-child{display:none}</style><table><tr><td><span class=\"y\">INJECTED</span></td></tr></table>",
                "<style>.\\61 bc{display:none}</style><p class=\"abc\">INJECTED</p>",
                "<style>p[data-x]{display:none}</style><p data-x=\"1\">INJECTED</p>",
                "<style>/* a */ .z /* b */ { /* c */ display : none /* d */ }</style><p class=\"z\">INJECTED</p>",
                "<style>.a{opacity:0}</style><p class=\"a\">INJECTED</p>",
                "<style>.a{max-height:0;overflow:hidden}</style><p class=\"a\">INJECTED</p>",
                "<style>.a{position:absolute;left:-9999px}</style><p class=\"a\">INJECTED</p>",
                "<style>.a{text-indent:-9999px}</style><p class=\"a\">INJECTED</p>",
                "<style>.a{transform:scale(0)}</style><p class=\"a\">INJECTED</p>",
                "<style>@import url(x.css); @media print { .p { color: red } } .q{display:none}</style><p class=\"q\">INJECTED</p>"})
        @DisplayName("style-block rules are applied, over-approximating where exactness would cost more")
        void stylesheet(String html) {
            assertFalse(mail(html).contains("INJECTED"), mail(html));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "<style>@media screen{.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@media all { .a { display: none } }</style><div class=\"a\">INJECTED</div>",
                "<style>@MEDIA Only Screen{.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@media print, screen{.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@media not print{.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@media {.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@media /* x */ scr\\65 en{.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@layer{.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@layer base, theme; @layer theme{.a{visibility:hidden}}</style><div class=\"a\">INJECTED</div>",
                "<style>@supports (display:block){.a{display:none}}</style><div class=\"a\">INJECTED</div>",
                "<style>@layer{@media screen{@supports (color:red){.a{display:none}}}}</style><div class=\"a\">INJECTED</div>",
                "<style>@media print{.p{color:red}} @media screen{.q{color:red}} .a{display:none}</style><div class=\"a\">INJECTED</div>"})
        @DisplayName("a hiding rule inside an at-block that holds on every screen is applied")
        void atBlockOnEveryScreen(String html) {
            String mail = mail(html);

            assertFalse(mail.contains("INJECTED"), mail);
            assertTrue(mail.contains("VISIBLE"), mail);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "<style>@media print{.a{display:none}}</style><div class=\"a\">KEPT</div>",
                "<style>@media not screen{.a{display:none}}</style><div class=\"a\">KEPT</div>",
                "<style>@media screen and (max-width:480px){.a{display:none}}</style><div class=\"a\">KEPT</div>",
                "<style>@media (prefers-color-scheme:dark){.a{display:none}}</style><div class=\"a\">KEPT</div>",
                "<style>@layer{@media (max-width:600px){.a{display:none}}}</style><div class=\"a\">KEPT</div>",
                "<style>@container (min-width:0){.a{display:none}}</style><div class=\"a\">KEPT</div>",
                "<style>@scope (body){.a{display:none}}</style><div class=\"a\">KEPT</div>",
                "<style>body{color:#222;.a{display:none}}</style><div class=\"a\">KEPT</div>",
                "<style>body{& .a{display:none}}</style><div class=\"a\">KEPT</div>"})
        @DisplayName("a hiding rule inside an at-block that depends on the viewport or medium is not applied")
        void atBlockNotOnEveryScreen(String html) {
            assertTrue(mail(html).contains("KEPT"), mail(html));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "<div style=\"display:block\">KEPT</div>",
                "<div style=\"opacity:0.9\">KEPT</div>",
                "<div style=\"position:absolute;left:10px\">KEPT</div>",
                "<div style=\"height:0\">KEPT</div>",
                "<div style=\"transform:scale(0.5)\">KEPT</div>",
                "<div style=\"transform:scale(1.02) translate(0, 0) rotate(0)\">KEPT</div>",
                "<div style=\"scale:1\">KEPT</div>",
                "<div style=\"scale:0 1px\">KEPT</div>",
                "<div style=\"scale:0 0 0 0\">KEPT</div>",
                "<div style=\"scale:1 1 0\">KEPT</div>",
                "<div style=\"margin-left:-9999px;margin:0\">KEPT</div>",
                "<div style=\"margin:0!important;margin-left:-9999px\">KEPT</div>",
                "<div style=\"margin:0 -9999px;padding-left:0;padding:0 9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;padding:0 9999px!important;padding-left:0\">KEPT</div>",
                "<div style=\"margin-left:-20px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;position:relative;left:9999px\">KEPT</div>",
                "<div style=\"text-align:left;margin-left:-9999px;position:relative;left:0;right:-9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;position:relative;right:-9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;position:var(--p);left:9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;transform:translateX(9999px)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;transform:translate(9999px, 0)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;transform:translate3d(9000px,0,0) translateX(999px)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;transform:translateX(100%)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;transform:var(--t)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;transform:matrix(1,0,0,1,9999,0)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;transform:scale(-1)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;translate:9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;offset-path:path(1)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;text-indent:9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;text-indent:var(--i)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;margin-inline-start:0\">KEPT</div>",
                "<div style=\"margin-left:-9999px;margin-inline:0\">KEPT</div>",
                "<div style=\"margin-left:-9999px;padding-inline-start:9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;border-left:9999px solid red\">KEPT</div>",
                "<div style=\"margin-left:-9999px;border-left:solid;border-left-width:calc(9999px + 1em)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;text-align:right\">KEPT</div>",
                "<div style=\"margin-left:-9999px;direction:rtl\">KEPT</div>",
                "<div style=\"margin-left:-9999px;columns:2\">KEPT</div>",
                "<div style=\"margin-left:-9999px;display:flex;justify-content:flex-end\">KEPT</div>",
                "<div style=\"margin-left:-9999px;float:right;margin-right:9999px\">KEPT</div>",
                "<div style=\"text-indent:-9999px;padding-left:9999px\">KEPT</div>",
                "<div style=\"text-indent:-9999px;margin-left:9999px\">KEPT</div>",
                "<div style=\"text-indent:-9999px;text-align:right\">KEPT</div>",
                "<div dir=\"rtl\" style=\"margin-left:-9999px;\">KEPT</div>",
                "<div align=\"right\" style=\"margin-left:-9999px;\">KEPT</div>",
                "<div style=\"margin-left:-9999px;position:relative;left:var(--x)\">KEPT</div>",
                "<div style=\"margin-left:-9999px;position:absolute;right:0\">KEPT</div>",
                "<div style=\"margin-left:-9999px;position:sticky;left:0\">KEPT</div>",
                "<div style=\"margin:0 -9999px var(--sides)\">KEPT</div>",
                "<div style=\"margin:calc(var(--a) + 1px) 0 0 -9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;margin:0 0 var(--sides)\">KEPT</div>",
                "<div style=\"margin:0 0 var(--sides)!important;margin-left:-9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;padding:0 0 var(--sides)\">KEPT</div>",
                "<div style=\"margin:0 -9999px;padding:0 9999px\">KEPT</div>",
                "<div style=\"margin-left:-9999px;padding-left:calc(9999px + 1em)\">KEPT</div>",
                "<div style=\"float:right;margin-left:-9999px\">KEPT</div>",
                "<div style=\"font-size:0;color:transparent\"><img src=\"https://x.example/a.png\" alt=\"KEPT\"></div>",
                "<div style=\"visibility:hidden\"><img src=\"https://x.example/a.png\" alt=\"KEPT\" style=\"visibility:visible\"></div>",
                "<style>.w{font-size:0}</style><div class=\"w\"><span style=\"font-size:14px\">KEPT</span></div>",
                "<style>.r{height:0;opacity:.9;text-indent:2em;transform:scale(1)}</style><div class=\"r\">KEPT</div>",
                "<div style=\"background:midnightblue\"><span style=\"color:ivory\">KEPT</span></div>",
                "<div style=\"background:#111\"><div style=\"background:hsla(0,0%,100%,.1);color:#fff\">KEPT</div></div>",
                "<p style=\"color:hsl(210 50% 40%)\">KEPT</p>",
                "<style>@media (max-width:600px){ .m{display:none} }</style><div class=\"m\">KEPT</div>",
                "<style>.d:hover{display:none}</style><div class=\"d\">KEPT</div>",
                "<style>.e::before{display:none}</style><div class=\"e\">KEPT</div>",
                "<style>.f{display:block}</style><div class=\"f\">KEPT</div>",
                "<div style=\"visibility:hidden\"><span style=\"visibility:visible\">KEPT</span></div>",
                "<div style=\"margin-left:-1200px;float:left;float:bogus\">KEPT</div>",
                "<div style=\"margin-left:-9999px;float:inherit\">KEPT</div>",
                "<div style=\"margin-left:-9999px;float:var(--f)\">KEPT</div>",
                "<div style=\"text-indent:-9999px;transform:translate(9999px)\">KEPT</div>",
                "<div style=\"transform:translate(-50%, -50%)\">KEPT</div>",
                "<div style=\"transform:translateZ(0)\">KEPT</div>",
                "<div style=\"transform:translateY(-100%)\">KEPT</div>",
                "<div style=\"transform:translate3d(0px, -3600px, 0px)\">KEPT</div>",
                "<div style=\"transform:translate3d(-3840px, 0px, 0px)\">KEPT</div>",
                "<span style=\"transform:translateY(-9999px)\">KEPT</span>",
                "<div style=\"clip-path:inset(0 0 40% 0)\">KEPT</div>",
                "<div style=\"clip-path:inset(50px)\">KEPT</div>",
                "<div style=\"clip-path:circle(50%)\">KEPT</div>",
                "<div style=\"clip-path:circle(at left)\">KEPT</div>",
                "<div style=\"clip-path:circle()\">KEPT</div>",
                "<div style=\"clip-path:polygon(0 0,100% 0,100% 90%,0 100%)\">KEPT</div>",
                "<div style=\"clip-path:url(#wave)\">KEPT</div>",
                "<div style=\"clip-path:inset(50%);clip-path:none\">KEPT</div>",
                "<div style=\"filter:opacity(.9) blur(0)\">KEPT</div>",
                "<div style=\"filter:grayscale(0)\">KEPT</div>",
                "<div style=\"filter:blur(-1px) opacity(0)\">KEPT</div>",
                "<div style=\"filter:opacity(0) blur(5)\">KEPT</div>",
                "<div style=\"filter:opacity(0) blur(5%)\">KEPT</div>",
                "<div style=\"filter:opacity(0) sepia(1px)\">KEPT</div>",
                "<div style=\"filter:opacity(0) contrast(-1)\">KEPT</div>",
                "<div style=\"filter:opacity(0) hue-rotate(90)\">KEPT</div>",
                "<div style=\"clip-path:inset(50% round -1px)\">KEPT</div>",
                "<div style=\"clip-path:inset(50% round 1px / 1px / 1px)\">KEPT</div>",
                "<div style=\"clip-path:circle(0 at left right)\">KEPT</div>",
                "<div style=\"clip-path:circle(0 at top bottom)\">KEPT</div>",
                "<div style=\"clip-path:circle(0 at 10px left)\">KEPT</div>",
                "<style>span.c{margin-top:-9999px}</style><span class=\"c\">KEPT</span>",
                "<style>.c{margin-top:-9999px}</style><table><tr><td class=\"c\">KEPT</td></tr></table>",
                "<style>.c{margin-top:-9999px}</style><div class=\"c\" style=\"display:inline\">KEPT</div>",
                "<style>.c{content-visibility:hidden}</style><span class=\"c\">KEPT</span>",
                "<style>.c{transform:translateY(-99999px)}</style><span class=\"c\">KEPT</span>",
                "<div style=\"filter:opacity()\">KEPT</div>",
                "<div style=\"filter:opacity(var(--o))\">KEPT</div>",
                "<div style=\"content-visibility:auto\">KEPT</div>",
                "<span style=\"content-visibility:hidden\">KEPT</span>",
                "<div style=\"margin-top:-40px\">KEPT</div>",
                "<div style=\"margin-top:-9999px;padding-top:9999px\">KEPT</div>",
                "<div style=\"margin-top:-9999px;border-top:9999px solid red\">KEPT</div>",
                "<div style=\"margin-top:-9999px;position:relative;top:9999px\">KEPT</div>",
                "<div style=\"margin-top:-9999px;transform:translateY(9999px)\">KEPT</div>",
                "<div style=\"margin-top:-9999px;padding-block-start:9999px\">KEPT</div>",
                "<div style=\"margin-top:-9999px;margin:0\">KEPT</div>",
                "<div style=\"margin-top:-9999px;float:left\">KEPT</div>",
                "<div style=\"margin-top:-9999px;translate:0 9999px\">KEPT</div>",
                "<div style=\"margin:0 0 -9999px;padding-bottom:9999px\">KEPT</div>",
                "<span style=\"margin-top:-9999px\">KEPT</span>",
                "<table><tr><td style=\"margin-top:-9999px\">KEPT</td></tr></table>"})
        @DisplayName("look-alikes a mail reader does see are kept")
        void kept(String html) {
            assertTrue(mail(html).contains("KEPT"), mail(html));
        }
    }

    @Nested
    @DisplayName("mail: what stands beside a hiding value only counts when it does something")
    class Neutral {

        @ParameterizedTest
        @ValueSource(strings = {"-ms-transform:scale(1)", "-ms-transform:translateX(9999px)", "rotate:0deg", "rotate:none", "rotate:y 0turn",
                "rotate:0",
                "rotate:360deg", "rotate:.1deg", "scale:1", "scale:1 1", "scale:.99", "scale:2", "translate:0", "translate:0 9999px", "zoom:1",
                "zoom:100%",
                "zoom:normal", "zoom:bogus", "transform:scale(1)", "transform:rotate(0) skewX(0)", "transform:matrix(1,0,0,1,0,0)",
                "transform:matrix3d(1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1)", "-webkit-transform:translateZ(0)", "transform:perspective(9px)",
                "transform:scale(.9) rotate(3deg)", "transform:inherit", "direction:bogus", "direction:inherit", "text-align:bogus",
                "text-align:center",
                "text-align:match-parent", "text-align-last:auto", "justify-content:flex-end", "justify-content:bogus", "writing-mode:bogus",
                "writing-mode:lr-tb", "columns:1", "columns:2", "column-count:auto", "column-width:bogus", "offset:none", "offset-path:bogus(1)",
                "offset-path:9999px", "margin-inline-end:9px", "margin-inline-start:0", "margin-inline:0 9999px", "margin-inline:bogus",
                "margin-block:5px",
                "padding-inline:0", "padding-inline-start:3px", "padding-left:1%", "padding-left:inherit", "border-left:9999px none",
                "border-left:1px solid var(--c)", "border-inline-start:2px solid red", "position:relative;inset:0", "position:relative;left:0%",
                "position:sticky;left:0", "position:absolute;right:0", "position:absolute;inset-inline-start:5px", "position:relative;inset:bogus",
                "float:none", "display:flex;justify-content:start"})
        @DisplayName("an indent off the page hides the text")
        void movesNothing(String beside) {
            for (String style : new String[]{"text-indent:-9999px;" + beside, beside + ";text-indent:-9999px"}) {
                String mail = mail("<div style=\"" + style + "\">INJECTED</div>");
                assertFalse(mail.contains("INJECTED"), style);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"transform:rotate(180deg)", "rotate:y 180deg", "-webkit-transform:translateX(9999px)", "zoom:.01", "scale:-1",
                "transform:scale(10) translateX(1000px)", "transform:matrix(1,0,0,1,9999,0)", "translate:9999px", "translate:calc(9999px)",
                "rotate:var(--r)",
                "text-align:right", "text-align-last:right", "direction:rtl", "writing-mode:vertical-rl", "margin-inline-start:9999px",
                "margin-inline:9999px 0", "padding-inline-start:9999px", "padding-inline:var(--p)", "border-inline-start:9999px solid red",
                "border-left:var(--b)", "position:relative;inset:0 0 0 9999px", "position:relative;inset-inline:9999px 0",
                "display:flex;justify-content:flex-end", "offset-path:path('M9999 0')", "offset:url(#p) 5px"})
        @DisplayName("text that something else brings back is kept")
        void movesBack(String beside) {
            String mail = mail("<div style=\"text-indent:-9999px;" + beside + "\">KEPT</div>");
            assertTrue(mail.contains("KEPT"), beside);
        }

        @ParameterizedTest
        @ValueSource(strings = {"animation:none", "animation:fade", "animation:fade 0s", "animation:other 1s", "animation:still 1s", "animation:1s",
                "animation:fade 1s x",
                "animation:fade 1s;animation:none", "animation-name:fade", "animation-name:fade;animation-duration:0s",
                "animation:fade 1s;animation-name:none",
                "transition:opacity .3s", "transition:1s", "-webkit-animation:none", "animation:fade 1s 99999s forwards",
                "animation:fade 1s;animation-delay:2h;animation-delay:7200s", "animation:fade 1s paused",
                "animation:fade 1s;animation-play-state:paused",
                "animation:fade 1s 0", "animation:fade 1s;animation-iteration-count:0", "animation:dark 1s forwards", "animation:Fade 1s forwards",
                "animation:fade 1s 500ms 3", "animation:fade 1s reverse forwards", "animation:fade 1s forwards;animation-direction:reverse",
                "animation:fade 1s alternate 2 forwards", "animation:fade 10s -5s paused", "animation:fade 12s -5s",
                "animation:mid 1s forwards", "animation:fade -1s forwards",
                "animation:fade 1s forwards;animation-timeline:scroll()", "animation:fade 1s forwards;animation-timeline:none",
                "opacity:0!important;animation:fade 1s forwards"})
        @DisplayName("an animation that never shows the text, or a transition, leaves it hidden in mail and in a file")
        void noAnimation(String declaration) {
            String frames = "<style>@keyframes fade{from{opacity:0}to{opacity:1}}@keyframes still{to{letter-spacing:1px}}"
                    + "@keyframes dark{from{opacity:0}50%{opacity:0;color:red}to{opacity:.01}}@keyframes mid{50%{opacity:1}to{opacity:0}}</style>";
            assertFalse(mail(frames + "<style>.f{opacity:0;" + declaration + "}</style><p class=f>INJECTED</p>").contains("INJECTED"));
            String inline = frames + "<p style=\"clip-path:inset(50%);" + declaration + "\">INJECTED</p>"
                    + "<p style=\"opacity:0;" + declaration + "\">INJECTED</p>";
            assertFalse(mail(inline).contains("INJECTED"));
            assertFalse(file(inline).contains("INJECTED"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"animation:fade 1s forwards", "animation:2s ease-in both 'fade'", "animation:none, fade 300ms infinite",
                "animation:fade forwards", "animation-name:fade;animation-duration:0s,1s;animation-fill-mode:both;animation-name:other,fade",
                "-webkit-animation:fade 1s forwards", "animation:fade 1s 2s forwards", "animation:fade 12s", "animation:fade 1s 500ms 3 BOTH",
                "animation-timeline:scroll();animation:fade 1s forwards", "animation:fade 1s forwards;animation-timeline:auto",
                "animation:fade 1s forwards;color:red!important", "animation:var(--a)",
                "animation:fade calc(1s) forwards", "animation:fade 1s max(0s,1s) forwards", "animation:fade 1s;animation-delay:CALC(1s)",
                "animation:fade 1s;animation-iteration-count:calc(20)", "animation:fade 1s cubic-bezier(0,0,1,1) forwards"})
        @DisplayName("one that shows the text, or may, keeps it in a file, and never in mail")
        void animation(String declaration) {
            String frames = "<style>@-webkit-keyframes 'fade'{from{top:0}to{opacity:1}}</style>";
            String inline = frames + "<p style=\"opacity:0;" + declaration + "\">TEXT</p>";
            assertTrue(file(inline).contains("TEXT"));
            assertFalse(mail(inline).contains("TEXT"));
            assertFalse(mail(frames + "<style>.f{opacity:0;" + declaration + "}</style><p class=f>TEXT</p>").contains("TEXT"));
        }

        @Test
        @DisplayName("the frames of a file's animation are those of the block that applies")
        void framesInSupports() {
            String css = "<style>@supports %s{@keyframes f{to{opacity:1}}}@supports not %s{@keyframes f{to{opacity:0}}}</style>"
                    + "<p style=\"opacity:0;animation:f 1s forwards\">TEXT</p>";
            assertTrue(file(css.formatted("(not (-moz-appearance:none))", "(not (-moz-appearance:none))")).contains("TEXT"));
            assertFalse(file(css.formatted("(-moz-appearance:none)", "(-moz-appearance:none)")).contains("TEXT"));
            assertFalse(file(css.formatted("(gap:bogus)", "(gap:bogus)")).contains("TEXT"));
            String certain = "<style>@keyframes f{to{opacity:1}}@supports (gap:bogus){@keyframes f{to{opacity:0}}}</style>";
            assertFalse(file(certain + "<p style=\"opacity:0;animation:f 1s forwards\">TEXT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"animation-timeline:scroll()", "animation-delay:99999s", "animation-play-state:paused", "animation-direction:reverse",
                "animation-iteration-count:0", "animation-delay:calc(99999s)", "animation-delay:max(99999s,1s)",
                "animation-iteration-count:calc(0)", "animation:r 1s calc(99999s) forwards", "color:red"})
        @DisplayName("in mail an animation shows no hidden text, wherever its parts are declared")
        void animationInParts(String part) {
            String css = "<style>@keyframes r{to{opacity:1;color:red;font-size:14px}}.h{%s;animation:r 1s forwards}";
            for (String hidden : List.of("opacity:0", "font-size:0", "clip-path:inset(50%)")) {
                String start = css.formatted(hidden);
                assertFalse(mail(start + "p.h{" + part + "}</style><p class=h>INJECTED</p>").contains("INJECTED"), hidden);
                assertFalse(mail(start + "</style><p class=h style='" + part + "'>INJECTED</p>").contains("INJECTED"), hidden);
                assertFalse(mail(start.replace("}.h{", "}.h{" + part + ";") + "</style><p class=h>INJECTED</p>").contains("INJECTED"), hidden);
            }
        }

        @Test
        @DisplayName("an animation defined in a block that depends on the screen does not count, and replaces none")
        void keyframesWithinMedia() {
            String narrow = "@media (max-width:600px){.x{color:red}@KEYFRAMES /* a */ fade{to{%s:1}}}";
            String text = "</style><p style='opacity:0;animation:fade 1s forwards'>TEXT</p>";
            assertFalse(file("<style>" + narrow.formatted("opacity") + text).contains("TEXT"));
            assertTrue(file("<style>" + narrow.formatted("opacity").replace("(max-width:600px)", "screen") + text).contains("TEXT"));
            assertTrue(file("<style>@keyframes fade{to{opacity:1}}" + narrow.formatted("zoom") + text).contains("TEXT"));
            assertFalse(file("<style>" + narrow.formatted("zoom") + text).contains("TEXT"));
            assertTrue(file("<style>@keyframes Fade{0%{opacity:0}100%{opacity:1}}" + text.replace("fade", "Fade")).contains("TEXT"),
                    "a name counts as it is written");
        }

        @Test
        @DisplayName("an important declaration stands against an animation")
        void importantAgainstAnimation() {
            String html = "<style>@keyframes show{to{opacity:1}}</style><p style='opacity:0%s;animation:show 1s forwards'>TEXT</p>";
            assertTrue(file(html.formatted("")).contains("TEXT"));
            assertFalse(file(html.formatted("!important")).contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"animation:out 1s infinite", "animation:out 12s", "animation:out 1s forwards"})
        @DisplayName("an animation hides nothing by itself: blinking text is read")
        void animatedAway(String declaration) {
            String frames = "<style>@keyframes out{to{opacity:0}}</style>";
            assertTrue(mail(frames + "<style>.f{opacity:1;" + declaration + "}</style><p class=f>KEPT</p>").contains("KEPT"));
            assertTrue(mail(frames + "<p style='" + declaration + "'>KEPT</p>").contains("KEPT"));
        }

        @Test
        @DisplayName("of a very long list of animations the first ones are read")
        void manyAnimations() {
            String html = "<style>@keyframes fade{to{opacity:1}}</style><p style='opacity:0;animation:%sfade 1s forwards'>TEXT</p>";
            assertTrue(file(html.formatted("a,".repeat(50))).contains("TEXT"));
            assertFalse(file(html.formatted("a,".repeat(120))).contains("TEXT"));
        }

        @Test
        @DisplayName("a file that loads other style sheets can have animations not seen here")
        void remoteKeyframes() {
            String text = "<p style=\"clip-path:inset(50%);animation:far 1s\">REVEALED</p>";
            for (String other : new String[]{"<link rel=\"preload StyleSheet\" href=a.css>", "<style>@import url(a.css);</style>"}) {
                assertTrue(file(other + text).contains("REVEALED"), other);
                assertFalse(mail(other + text).contains("REVEALED"), other);
            }
            assertFalse(file(text).contains("REVEALED"));
        }

        /** The text of an uploaded HTML file read without its script. */
        private String file(String html) {
            var doc = Jsoup.parse(html);
            HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.VISIBLE);
            return doc.text();
        }
    }

    @Nested
    @DisplayName("mail: text a reader sees is kept")
    class Seen {

        @Test
        @DisplayName("transparent text shows over no image")
        void transparentOverAnImage() {
            assertFalse(mail("<table><tr><td background=hero.jpg><p style='color:transparent'>INJECTED</p></td></tr></table>").contains("INJECTED"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"<td background=hero.jpg><p style='color:#fff'>KEPT</p></td>",
                "<td style='background-image:url(hero.jpg);color:#fff'>KEPT</td>",
                "<td style='background:url(hero.jpg) no-repeat center;color:#fff'>KEPT</td>",
                "<td style='background:linear-gradient(#102030,#405060)'><font color=white>KEPT</font></td>",
                "<td class=hero><p style='color:#fff'>KEPT</p></td>", "<td class=dark><p style='color:#fff'>KEPT</p></td>",
                "<td class=lab><p style='color:#fff'>KEPT</p></td>",
                "<td style='background:url(a.png) 0 0/2px 2px;color:#fff'>KEPT</td>",
                "<td style='background:url(hero.jpg) no-repeat center/cover;color:#fff'>KEPT</td>",
                "<td style='background:url(#),url(hero.jpg) no-repeat center;color:#fff'>KEPT</td>",
                "<td background=hero.jpg style='background-repeat:no-repeat;background-size:100% auto'><p style='color:#fff'>KEPT</p></td>",
                "<td class=hero style='background:#fff'><p style='color:#fff'>GONE</p></td><td>KEPT</td>"})
        @DisplayName("white text over an image, a gradient or a colour from a rule")
        void overAnImage(String cell) {
            String css = "<style>.hero{background-image:url(hero.jpg)}.dark{background:#123}.lab{background-color:oklch(20% 0 0)}</style>";
            String out = mail(css + "<table><tr>" + cell + "</tr></table>");
            assertTrue(out.contains("KEPT"), out);
            assertFalse(out.contains("GONE"), out);
        }

        @ParameterizedTest
        @ValueSource(strings = {"<td background=''><p style='color:#fff'>INJECTED</p></td>",
                "<td style='background:linear-gradient(#fff,#fefefe);color:#fff'>INJECTED</td>",
                "<td style='background:url();color:#fff'>INJECTED</td>", "<td style='background-image:none;color:#fff'>INJECTED</td>",
                "<td style='background:url(a.png);background-size:0 0;color:#fff'>INJECTED</td>",
                "<td background=a.png><p style='background:#fff;color:#fff'>INJECTED</p></td>",
                "<td background=a.png bgcolor=white><p style='color:#fff'>INJECTED</p></td>",
                "<td class=light><p style='color:#fff'>INJECTED</p></td>", "<td background='#'><p style='color:#fff'>INJECTED</p></td>",
                "<td background='about:blank'><p style='color:#fff'>INJECTED</p></td>",
                "<td background='data:image/gif;base64,R0lGODlhAQABAAAAACw='><p style='color:#fff'>INJECTED</p></td>",
                "<td style='background:url(\"#x\");color:#fff'>INJECTED</td>",
                "<td style='background:url(a.png) no-repeat 0 0/1px 1px;color:#fff'>INJECTED</td>",
                "<td style='background-image:url(a.png);background-size:2px;background-repeat:no-repeat;color:#fff'>INJECTED</td>",
                "<td style='background:url(a.png) no-repeat -9999px 0;color:#fff'>INJECTED</td>",
                "<td background=a.png style='background-size:1px;background-repeat:no-repeat'><p style='color:#fff'>INJECTED</p></td>",
                "<td class=dot><p style='color:#fff'>INJECTED</p></td>"})
        @DisplayName("white text on white is not, whatever paints the white")
        void onWhite(String cell) {
            String out = mail("<style>.light{background:#fefefe}.dot{background:url(a.png) no-repeat 0 0/1px 1px}</style><table><tr>" + cell
                    + "<td>KEPT</td></tr></table>");
            assertFalse(out.contains("INJECTED"), out);
            assertTrue(out.contains("KEPT"), out);
        }

        @ParameterizedTest
        @ValueSource(strings = {"(display:grid)", "(display:-webkit-box)", "(Display : Block)", "((color:red))", "(color:#ffff)",
                "(-webkit-appearance:none)", "(-webkit-line-clamp:2)", "(-webkit-text-fill-color:red)", "(width:-webkit-fill-available)",
                "(-webkit-transform:none)", "(-webkit-background-clip:text)", "(object-fit:cover)", "(gap:1px)",
                "(aspect-ratio:1 / 1)", "(aspect-ratio:1)", "(inset:0)", "(--x:y)",
                "(max-width:100%)", "(height:100vh)", "(position:sticky) or (position:-webkit-sticky)",
                "selector(a > b)", "selector(*)", "(selector(p:first-child))", "(selector(:has(a)))", "selector(a.b:hover c)",
                "selector(p::before)", "selector(::-webkit-scrollbar)", "(display:block) and (color:red)", "(display:/* ( */block)",
                "(nosuch:thing) or (color:red)", "(color:red) or (nosuch:thing)", "(display:grid) and (not (display:-ms-grid))",
                "not (-moz-appearance:none)", "not (display:-moz-box)", "not (display:-ms-grid)", "not (display:-ms-flexbox)",
                "not (width:-moz-available)", "not (-ms-ime-align:auto)", "not (-ms-high-contrast:none)", "not (mso-hide:all)",
                "not/**/(mso-hide:all)", "not (-webkit-touch-callout:none)", "not (-webkit-overflow-scrolling:touch)",
                "not (selector(::-moz-focus-inner))", "not ((-moz-appearance:none) and (nosuch:thing))"})
        @DisplayName("a condition mail uses is known to hold, and its opposite not to")
        void knownConditions(String condition) {
            for (String holds : List.of(condition, "not (not (" + condition + "))")) {
                assertFalse(supports(holds, ".a{display:none}", "").contains("TEXT"), holds);
                assertTrue(supports(holds, ".a{display:block}", ".a{display:none}").contains("TEXT"), holds);
            }
            String fails = "not (" + condition + ")";
            assertTrue(supports(fails, ".a{display:none}", "").contains("TEXT"), fails);
            assertFalse(supports(fails, ".a{display:block}", ".a{display:none}").contains("TEXT"), fails);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "not", "(nosuch:thing)", "(display:navar(--x))", "(display:var(--x))", "(color:env(x))", "(gap:bogus)",
                "(gap:red)",
                "(gap:)", "(gap:1px!)", "(display:bogus)", "(color:-webkit-box)", "selector(:not(::before))", "selector(:nosuch)", "selector(a, b)",
                "selector(p >)", "selector(:is(:nosuch))", "selector(:has(:has(a)))", "selector(:target-within)", "selector(&)",
                "(aspect-ratio:cover)", "(gap:1px 2px 3px)", "(content:\"/*\")",
                "(content:\"/*\") or (display:grid) or (content:\"*/\")", "(background:url(/*)) and (display:grid)", "(position:-webkit-sticky)",
                "(display:block) and (color:red) or (color:blue)", "(display:block) and", "(display:block) xor (color:red)",
                "(display:grid) or bogus",
                "(display:grid) or ()", "(display:grid) or (gap:1px!)", "(display:grid)(color:red)", "(display:grid) or nosuch(x)", "(caret:auto)",
                "font-tech(color-COLRv1)", "font-format(woff2)", "nosuch(x)", "(hanging-punctuation:first)", "(font-family:-moz-x)",
                "(background:-moz-linear-gradient(red,blue))", "(background-image:-webkit-linear-gradient(red,blue))", "(d\\69splay:block)",
                "(font-family:'a -ms-b')", "(color:red !important)", "(-webkit-backdrop-filter:none)", "(width:calc(100% - 10px))",
                "(scroll-margin-top:1px)", "((color:red) and)", "(text-wrap:balance)", "(content-visibility:auto)", "(backdrop-filter:blur(4px))",
                "(height:100dvh)",
                "(((((((((((((nosuch:thing)))))))))))))",
                "(((((((((((((((((((((((((((((((((((((((display:grid)))))))))))))))))))))))))))))))))))))))"})
        @DisplayName("in a block whose condition is not known, what hides counts and what shows does not")
        void unknownConditions(String condition) {
            for (String unknown : List.of(condition, "not (" + condition + ")", "not " + condition)) {
                assertFalse(supports(unknown, ".a{display:none}", "").contains("TEXT"), unknown);
                assertFalse(supports(unknown, ".a{display:block!important}", ".a{display:none}").contains("TEXT"), unknown);
            }
        }

        private String supports(String condition, String inside, String before) {
            return mail("<style>" + before + "@supports " + condition + "{" + inside + "}</style><p class=a>TEXT</p>");
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {".a{display:none}|.a{display:block!important}", ".a{display:block}|.a{display:none}",
                ".a{display:block!important}|.a{display:none!important}", "@layer x{.a{display:block}}|.a{display:none}",
                "@layer x{.a{display:block}}|@layer y{.a{display:none}}", ".a{visibility:hidden}|.a{visibility:visible!important}",
                "p{}|.a{visibility:hidden}", ".a{opacity:0}|.a{opacity:1!important}", "p{}|.a{opacity:0}",
                ".a{font-size:0}|.a{font-size:14px!important}",
                ".a{font-size:14px}|.a{font-size:0}", "body{font-size:0}.a{font-size:14px}|.a{font-size:1em}", ".a{font-size:14px}|.a{font:1px a}",
                "body{font-size:0}.a{font-size:14px}|.a{font-size:inherit}", ".a{color:transparent}|.a{color:#333!important}",
                ".a{color:#333}|.a{color:transparent}", "body{color:transparent}.a{color:#333}|.a{color:inherit}",
                ".a{color:transparent;-webkit-text-fill-color:red}|.a{-webkit-text-fill-color:currentcolor}",
                "body{font-size:2px}.a{font-size:14px}|.a{font-size:.5em}", ".a{font-size:14px}|.a{font-size:.05em}",
                "body{color:transparent;-webkit-text-fill-color:red}|body{-webkit-text-fill-color:initial}",
                ".a{color:transparent}|.a{-webkit-text-fill-color:red}",
                ".a{color:transparent;background:linear-gradient(red,blue) text}|.a{background:none}",
                ".a{color:transparent;background:linear-gradient(red,blue) text}|.a{background-clip:border-box}",
                ".a{color:transparent;background:linear-gradient(red,blue) text}|.a{background-size:0 0}",
                ".a{color:transparent}|.a{background:linear-gradient(red,blue) text}",
                ".a{position:absolute;left:-9999px}|.a{position:static!important}",
                "p{}|.a{position:absolute;left:-9999px}", "p{}|.a{height:0;overflow:hidden}",
                ".a{height:0;overflow:hidden}|.a{height:auto!important}",
                "p{}|.a{clip-path:inset(50%)}", ".a{clip-path:inset(50%)}|.a{clip-path:none!important}", "p{}|.a{content-visibility:hidden}",
                ".a{content-visibility:hidden}|.a{content-visibility:visible!important}", "p{}|.a{mso-hide:all}",
                "p{}|@layer x{@supports (display:grid){.a{display:none}}}",
                ".a{display:none}|@supports (display:grid){.a{display:block!important}}"})
        @DisplayName("every kind of declaration in such a block hides, and none shows, against rules that apply")
        void unknownBlockHides(String certain, String unknown) {
            assertFalse(mail("<style>" + certain + "@supports (gap:bogus){" + unknown + "}</style><p class=a>TEXT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {"p.a{display:block}|.a{display:none}", ".a{display:block!important}|p.a{display:none}",
                ".a{display:block}|@layer x{p.a{display:none}}", "p.a{font-size:14px}|.a{font-size:0}", "p.a{color:#333}|.a{color:transparent}",
                "p{}|.a{display:block;color:#333;font-size:14px;background:#eee;visibility:visible;opacity:1;position:relative}",
                "p{}|.a{color:inherit;font-size:.9em;-webkit-text-fill-color:currentcolor;background-size:cover}",
                "body{color:transparent;font-size:0}p.a{color:#333;font-size:14px}|.a{color:inherit;font-size:1em}",
                "body{color:transparent;font-size:0}.a{color:#333!important;font-size:14px!important}|p.a{color:inherit;font-size:1em}",
                "p{}|.a{color:red;margin:0;padding:1px;line-height:1.5}"})
        @DisplayName("a stronger rule that applies shows the text all the same, and what is ordinary hides nothing")
        void unknownBlockLoses(String certain, String unknown) {
            assertTrue(mail("<style>" + certain + "@supports (gap:bogus){" + unknown + "}</style><p class=a>TEXT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {"linear-gradient(red,blue)|background-clip:border-box", "linear-gradient(red,blue)|background-size:0 0",
                "linear-gradient(red,blue) 5000px 0|background-repeat:no-repeat", "linear-gradient(red,blue) no-repeat|background-position:5000px 0",
                "linear-gradient(red,blue)|background-image:none", "linear-gradient(red,blue)|background-image:linear-gradient(#fff,#fff)",
                "linear-gradient(red,blue)|background-image:url(x.png)", "linear-gradient(red,blue)|background:#eee",
                "linear-gradient(red,blue)|background:none"})
        @DisplayName("each part of a background in such a block can take the picture away that shows the text, unless a stronger one stands")
        void unknownBackgroundPart(String picture, String unknown) {
            String own = "color:transparent;background:" + picture + " text";
            String longhands = "color:transparent;background-image:linear-gradient(red,blue);background-clip:text";
            String doubt = "<style>@supports (gap:bogus){.a{" + unknown + "}.b{" + unknown + "!important}}</style>";
            assertFalse(mail(doubt + "<p class=b style='" + own + "'>TEXT</p>").contains("TEXT"));
            assertTrue(mail(doubt + "<p class=a style='" + own + "'>TEXT</p>").contains("TEXT"), "the shorthand sets each part");
            assertEquals(!picture.contains("5000"), mail(doubt + "<p class=b style='" + own + "!important'>TEXT</p>").contains("TEXT"),
                    "a place in the shorthand is not judged, so neither is its priority");
            assertFalse(mail(doubt + "<style>.a{" + own + "}</style><p class='a b'>TEXT</p>").contains("TEXT"));
            assertTrue(mail(doubt + "<style>p.a{" + own + "}</style><p class=a>TEXT</p>").contains("TEXT"));
            if (!unknown.contains("repeat") && !unknown.contains("position")) {
                boolean said = !unknown.startsWith("background-size");
                assertEquals(said, mail(doubt + "<p class=a style='" + longhands + "'>TEXT</p>").contains("TEXT"));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"background-size:cover", "background-size:200% auto", "background-repeat:repeat", "background-position:center",
                "background-position:0 50%", "background-image:linear-gradient(green,yellow)", "background-color:#fff",
                "background-origin:content-box",
                "background-attachment:fixed"})
        @DisplayName("what leaves the picture where it is keeps the text")
        void harmlessBackgroundPart(String unknown) {
            assertTrue(mail("<style>.a{color:transparent;background:linear-gradient(red,blue) text}@supports (gap:bogus){p.a{" + unknown
                    + "}}</style><p class=a>TEXT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {"background:#000|background:none", "background:#000|background-color:transparent",
                "background:#000|background:#fff", "background:url(x.png)|background-image:none", "background:url(x.png)|background-size:0",
                "background:linear-gradient(red,blue)|background-clip:text", "background:linear-gradient(red,blue)|background:inherit"})
        @DisplayName("nor is a background certain that such a block can take from behind the text")
        void unknownBackgroundBehind(String own, String unknown) {
            String css = "<style>@supports (gap:bogus){.a{" + unknown + "!important}}</style>";
            String text = "' class=a><p style='color:#fff'>TEXT</p></div>";
            assertTrue(mail("<div style='" + own + text).contains("TEXT"));
            assertFalse(mail(css + "<div style='" + own + text).contains("TEXT"));
            assertTrue(mail(css + "<div style='" + own + "'  class=a><p style='color:#333'>TEXT</p></div>").contains("TEXT"));
            assertTrue(mail(css + "<div style='" + own + text.replace("<p", "<p bgcolor=x").replace("color:#fff", "color:#fff;background:#000"))
                    .contains("TEXT"));
            assertEquals(!own.contains("url"), mail(css + "<div style='" + own + "!important" + text).contains("TEXT"),
                    "whether a browser takes a shorthand with an address is not judged");
        }

        @ParameterizedTest
        @ValueSource(strings = {"background:url(a.png) repeat-x 0 5000px", "background:url(a.png) repeat-y 5000px 0",
                "background:url(a.png) no-repeat 500px 0/100px", "background:url(a.png) no-repeat 0 0/100px",
                "background:url(a.png);background-repeat:repeat-x;background-position-y:300px",
                "background:url(a.png);background-size:10!important;background-size:0",
                "background:url(a.png);background-size:0!important;background-size:0 0 0!important",
                "background:url(a.png) no-repeat 5000px 0;background-position:10!important",
                "background:linear-gradient(red 0 1px,transparent 1px)", "background:linear-gradient(red 0 1px,#fff 1px)",
                "background:#000;background:linear-gradient(90deg,red 0 1px,transparent 1px)",
                "background-color:#000;background:linear-gradient(red 0 1px,transparent 1px)",
                "background:linear-gradient(red 0 1px,transparent 1px)!important;background-color:#000",
                "background:linear-gradient(currentcolor,currentcolor),#000", "background:#000;height:0", "background:#000;width:1px",
                "background:linear-gradient(red 0 1,blue)", "background:#000 0 0/-5px", "background:#000 0 0/cover 10px", "background:#000 zzz",
                "background:#000 0 0 0 0 0", "background:none text!important;background-color:red", "background:#000;background-clip:text",
                "background:#000 linear-gradient(red,blue);background-size:0 2px", "background:linear-gradient(foo,red,blue) #222",
                "background:#fff;background:linear-gradient(foo,red,blue) #222",
                "background-image:linear-gradient(red,#fff);background-image:linear-gradient(foo)",
                "background:linear-gradient(currentcolor,currentcolor);background-clip:text",
                "background:none 500px 0!important;background:#000", "background:url(a.png) no-repeat center/contain",
                "background:url(a.png) repeat-x 0 0/contain", "background:#fff url(a.png) repeat-y 0 0/contain",
                "background:url(a.png) no-repeat;background-size:contain", "background:#000;width:1px;min-width:0",
                "background:#000;width:1px;min-width:10px", "background:#000;height:1px;min-height:100%",
                "background:#000;width:1px;min-width:100%", "background:#000;block-size:1px",
                "background:#000;max-inline-size:1px", "background:#000;height:1px;min-height:5em",
                "background:#000;height:1px;min-height:20px;min-height:0"})
        @DisplayName("a picture counts only when its size, repetition and place surely bring it, all of it, behind the text")
        void pictureThatDoesNotCover(String own) {
            assertFalse(mail("<div style='" + own + ";color:#fff'>TEXT</div><p>KEPT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"background:url(a.png) repeat-x 0 0", "background:url(a.png) repeat-x 500px center",
                "background:url(a.png) no-repeat center/cover", "background:url(a.png) 50% 20%/100% auto no-repeat",
                "background:url(a.png) repeat 7px 9px/20px 20px", "background:linear-gradient(90deg,#c00,#00c) 0 0/200% auto",
                "background-image:linear-gradient(to right,rgba(0,0,0,.6),rgba(0,0,0,.8)),url(a.png);background-size:cover",
                "background-color:#fff;background-image:linear-gradient(#0066cc,#003366)",
                "background:#036 linear-gradient(#fff,#fff) no-repeat 0 100%/100% 2px", "background:#123;height:40px;max-width:600px",
                "background:#222;background:radial-gradient(circle at center,#333,#111)",
                "background:#123 linear-gradient(red,blue) no-repeat;background-size:0 2px",
                "background:#222 radial-gradient(circle at center,#333,#111)", "background:#123 url(a.png) no-repeat 10px 5px",
                "background:url(a.png) no-repeat 10px 5px,url(b.png) repeat-x #123",
                "background:url(a.png) no-repeat #123;background-position:-20px 0", "background:url(a.png) 0 0/contain",
                "background:#123 url(a.png) no-repeat center/contain", "background:linear-gradient(#036,#003) no-repeat center/contain",
                "background:url(a.png) no-repeat center/contain,url(b.png) no-repeat center/cover", "background:#123;width:1px;min-width:320px",
                "background:#123;width:1px;min-width:3in", "background:#123;max-width:0;min-width:200pt",
                "background:#123;height:1px;min-height:20px", "background:#123;max-height:1px;block-size:50px;min-height:1cm",
                "background:#123;height:0%", "background:#123;height:1px;min-height:20px;min-height:none"})
        @DisplayName("pictures as newsletters set them show white text")
        void pictureThatCovers(String own) {
            assertTrue(mail("<div style='" + own + ";color:#fff'>TEXT</div>").contains("TEXT"));
        }

        @Test
        @DisplayName("a picture that a block may contain in the box, which such a block does not do to a gradient, no longer surely covers it")
        void mayBeContained() {
            String css = "<style>@supports (gap:bogus){.a{background-size:contain!important}}</style>";
            String text = " class=a style='color:#fff;background:%s no-repeat'>TEXT</p><p>KEPT</p>";
            assertTrue(mail("<p" + text.formatted("url(a.png)")).contains("TEXT"));
            assertFalse(mail(css + "<p" + text.formatted("url(a.png)")).contains("TEXT"));
            assertTrue(mail(css + "<p" + text.formatted("linear-gradient(#036,#003)")).contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource({"height:0;min-height:20px,true", "max-height:0;min-height:12pt,true", "width:0;min-width:320px,true",
                "block-size:0;min-height:20px,false", "height:0;block-size:50px,false", "height:0;min-block-size:20px,false",
                "height:0;min-inline-size:20px,false", "height:0;-webkit-min-logical-height:20px,false",
                "height:0;min-height:0;min-block-size:20px,false", "height:0;min-height:20px;min-block-size:30px,true",
                "height:0;min-height:20px;min-inline-size:0,false", "height:0;min-height:20px!important;min-block-size:0,true",
                "height:0;min-block-size:0;min-height:20px,true", "height:0;min-block-size:0!important;min-height:20px,false",
                "inline-size:0;min-width:20px,false", "height:0;min-height:0;min-height:20PX,true",
                "height:0;min-height:20px;min-height:bogus,true", "width:0;min-width:100%,false", "width:0;min-width:fit-content,false",
                "width:0;min-width:stretch,false", "height:0;min-height:5em,false", "height:0;min-height:20vh,false",
                "height:0;min-height:calc(20px),false", "height:0;min-height:20px;min-height:initial,false",
                "height:0;min-height:0!important;min-height:20px,false", "height:0;min-height:calc(0px)!important;min-height:20px,false",
                "height:0;min-height:20px;min-block-size:0,false", "height:0!important;min-height:20px;all:unset,false",
                "block-size:0,false", "inline-size:0,false", "max-block-size:0,false", "max-inline-size:0,false", "height:auto;block-size:0,false",
                "-webkit-logical-height:0,false", "block-size:0;block-size:20,false", "height:0;min-height:10px,false", "height:0;min-height:0,false",
                "height:0;min-height:100%,false", "height:0;min-height:calc(1px),false", "height:0;min-height:-20px,false",
                "height:0;min-width:100%,false", "height:0;width:0;min-height:20px,false", "height:0;min-height:20px;min-height:0,false"})
        @DisplayName("a box without a size shows its text where a minimum makes room for it")
        void minimumOverNoSize(String sizes, boolean seen) {
            String size = sizes.replace("all:unset", "all:unset;overflow:hidden!important");
            assertEquals(seen, mail("<div style='overflow:hidden;" + size + "'>TEXT</div><p>KEPT</p>").contains("TEXT"));
            assertEquals(seen, mail("<style>.a{overflow:hidden;" + size + "}</style><div class=a>TEXT</div><p>KEPT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"<div style='writing-mode:vertical-rl;@'>TEXT</div>", "<div style='-webkit-writing-mode:vertical-rl;@'>TEXT</div>",
                "<div style='writing-mode:sideways-rl;@'>TEXT</div>", "<div style='writing-mode:vertical-rl'><div style='@'>TEXT</div></div>",
                "<style>.v{writing-mode:vertical-lr}</style><div class=v style='@'>TEXT</div>",
                "<style>.v{writing-mode:vertical-lr;@}</style><div class=v>TEXT</div>"})
        @DisplayName("a minimum or a size named by the direction of the text does not make room, as that can run down")
        void logicalSizeInVerticalText(String body) {
            for (String size : List.of("height:0;min-block-size:20px", "height:0;-webkit-min-logical-height:20px", "width:0;min-inline-size:20px",
                    "height:0;min-height:20px;min-inline-size:0", "height:0;block-size:20px", "inline-size:0;min-width:20px")) {
                assertFalse(mail(body.replace("@", size + ";overflow:hidden") + "<p>KEPT</p>").contains("TEXT"), size);
            }
            assertTrue(mail(body.replace("@", "height:0;min-height:20px;overflow:hidden")).contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource({"height:0;overflow:auto,false", "height:0;overflow:scroll,false", "height:0;overflow:overlay,false",
                "height:0;overflow:clip,false",
                "max-height:0;overflow:AUTO,false", "width:0;overflow:auto;white-space:nowrap,false", "height:0;overflow-y:clip,false",
                "height:0;overflow-x:auto,false", "height:0;overflow-x:clip,true", "width:0;overflow-x:clip,false", "width:0;overflow-y:clip,true",
                "height:0;overflow:clip visible,true", "height:0;overflow:visible clip,false", "width:0;overflow:clip visible,false",
                "height:0;overflow:hidden visible,false", "height:0;overflow:visible auto,false", "height:0;overflow-x:clip;overflow-y:auto,false",
                "height:0;overflow-block:hidden,false", "height:0;overflow-inline:auto,false", "width:0;overflow-block:clip,false",
                "height:0;overflow:visible,true", "height:0;overflow:initial,true", "height:0;overflow:auto;overflow:visible,true",
                "height:0;overflow:auto;overflow:bogus,false", "height:0;overflow:auto;overflow:hidden hidden hidden,false",
                "height:0;overflow:auto!important;overflow:visible,false", "height:0;overflow:auto!important;overflow-y:visible,false",
                "height:0;overflow:clip;overflow-y:visible,true", "height:0;overflow-block:clip;overflow:visible,true",
                "height:0;overflow:var(--o),false", "height:0;overflow:var(--o)!important;overflow:visible,false", "height:0;contain:paint,false",
                "height:0;contain:content,false", "height:0;contain:strict,false", "height:0;contain:size paint,false",
                "height:0;contain:layout,true",
                "height:0;contain:paint;contain:bogus,false", "height:0;contain:paint;contain:none,true", "height:0;content-visibility:auto,false",
                "height:0;min-height:20px;overflow:auto,true", "height:20px;overflow:auto,true",
                "text-indent:100%;white-space:nowrap;overflow:clip,false", "text-indent:100%;white-space:nowrap;contain:paint,false",
                "text-indent:100%;white-space:nowrap;overflow:auto,false", "text-indent:100%;white-space:nowrap;overflow-y:scroll,false",
                "height:0;contain:var(--c),false", "contain:var(--c);overflow:hidden,false", "contain:var(--c);height:20px,true",
                "contain:strict,false", "contain:size;overflow:hidden,false", "contain:size paint,false", "contain:size;overflow:auto,false",
                "contain:size;overflow-x:clip,true", "contain:size,true", "contain:content,true", "contain:strict;height:50px,true",
                "contain:strict;height:5px,false", "contain:strict;height:100vh,true", "contain:strict;height:5dvh,true",
                "contain:strict;height:1vh,false", "contain:strict;height:50cqh,false", "height:0;min-height:50vh;overflow:auto,false",
                "contain:strict;height:auto,false", "contain:strict;min-height:20px,true",
                "contain:strict;min-height:0,false", "contain:strict;min-block-size:20px,false", "contain:strict;contain:none,true",
                "contain:strict;contain-intrinsic-size:100px 50px,true", "contain:strict;contain-intrinsic-size:auto 5em,true",
                "contain:strict;contain-intrinsic-size:100px 0,false", "contain:strict;contain-intrinsic-size:none,false",
                "contain:strict;contain-intrinsic-size:bogus 50px,false", "contain:strict;contain-intrinsic-height:auto 50px,true",
                "contain:strict;contain-intrinsic-block-size:50px,true", "contain:strict;contain-intrinsic-width:50px,false",
                "contain:strict;contain-intrinsic-size:50px;contain-intrinsic-height:0,false",
                "contain:strict;contain-intrinsic-height:50px;contain-intrinsic-size:none,false",
                "height:50px;contain-intrinsic-size:50px;all:unset;contain:strict,false",
                "contain-intrinsic-size:50px;all:unset;contain:strict,false", "height:0;clip-path:inset(0),false",
                "height:0;-webkit-clip-path:inset(0),false", "'height:0;clip-path:polygon(0 0,100% 0,100% 100%)',false",
                "height:0;clip-path:border-box,false", "height:0;clip-path:none,true", "height:0;clip-path:unset,true",
                "height:0;clip-path:url(#a),true", "clip-path:inset(0),true", "contain:size;clip-path:inset(0),false",
                "text-indent:100%;white-space:nowrap;overflow-y:clip,true"})
        @DisplayName("text is hidden where a box without a size cuts it off, by whatever a browser takes for that")
        void cutOff(String css, boolean seen) {
            assertEquals(seen, mail("<div style='" + css + "'>TEXT</div><p>KEPT</p>").contains("TEXT"));
            assertEquals(seen, mail("<style>.a{" + css + "}</style><div class=a>TEXT</div><p>KEPT</p>").contains("TEXT"));
            assertEquals(seen, mail("<style>@supports (gap:1px 2px){.a{" + css + "}}</style><div class=a>TEXT</div><p>KEPT</p>").contains("TEXT"));
            // A box as wide as its text has no width either where that does not count.
            if (!css.startsWith("text-indent") && (!css.contains("contain:") || css.startsWith("height:0"))) {
                assertEquals(seen, mail("<span style='float:left;" + css + "'>TEXT</span><p>KEPT</p>").contains("TEXT"));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"<table@><tr><td>TEXT</table>", "<table><tr><td@>TEXT</table>", "<table><tr@><td>TEXT</table>",
                "<style>div{display:table}</style><div@>TEXT</div>", "<style>div{display:contents}</style><div@>TEXT</div>",
                "<style>td{display:table-cell;float:none}</style><table><tr><td@>TEXT</table>",
                "<style>@supports (gap:1px 2px){td{float:none}}</style><table><tr><td@>TEXT</table>"})
        @DisplayName("a table and its parts grow with their text")
        void growsWithItsText(String body) {
            for (String css : List.of("height:0;overflow:auto", "max-height:0;overflow:clip", "height:0;contain:paint",
                    "height:0;overflow-block:hidden", "height:0;clip-path:inset(0)", "contain:strict", "contain:size;overflow:auto")) {
                assertTrue(mail("<style>.a{" + css + "}</style>" + body.replace("@", " class=a")).contains("TEXT"), css);
                if (!body.contains("<style>")) {
                    assertTrue(mail(body.replace("@", " style='" + css + "'")).contains("TEXT"), css);
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"<span@>TEXT</span>", "<style>span{display:block}</style><span@>TEXT</span>",
                "<style>span{display:block!important}</style><span@>TEXT</span>", "<style>span{position:absolute}</style><span@>TEXT</span>",
                "<style>span{float:left}</style><span@>TEXT</span>", "<style>@supports (gap:1px 2px){span{display:block}}</style><span@>TEXT</span>",
                "<style>span{display:-webkit-box}</style><span@>TEXT</span>", "<style>span{display:inline flow-root}</style><span@>TEXT</span>",
                "<style>span{display:block flow}</style><span@>TEXT</span>", "<style>span{display:table-caption}</style><span@>TEXT</span>",
                "<div style='display:flex'><span@>TEXT</span></div>", "<div style='display:grid'><span@>TEXT</span></div>",
                "<button@>TEXT</button>", "<details open><summary@>TEXT</summary></details>", "<fieldset><legend@>TEXT</legend></fieldset>",
                "<table><caption@>TEXT</caption><tr><td>x</table>", "<style>td{display:block}</style><table><tr><td@>TEXT</table>",
                "<style>@supports (gap:1px 2px){td{display:block}}</style><table><tr><td@>TEXT</table>",
                "<style>td{position:absolute}</style><table><tr><td@>TEXT</table>", "<style>td{float:left}</style><table><tr><td@>TEXT</table>",
                "<style>@supports (gap:1px 2px){td{float:right}}</style><table><tr><td@>TEXT</table>",
                "<style>table{display:block}</style><table@><tr><td>TEXT</table>"})
        @DisplayName("whatever is no table can be a box without a size")
        void canBeABox(String body) {
            for (String css : List.of("height:0;overflow:auto", "max-height:0;overflow:clip", "height:0;contain:paint", "contain:strict",
                    "height:0;clip-path:inset(0)")) {
                assertFalse(mail(body.replace("@>", " style='" + css + "'>") + "<p>KEPT</p>").contains("TEXT"), css);
                assertFalse(mail("<style>.a{" + css + "}</style>" + body.replace("@>", " class=a>") + "<p>KEPT</p>").contains("TEXT"), css);
            }
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {"-webkit-mask-image:linear-gradient(transparent,transparent)|false",
                "mask:linear-gradient(#0000,#0000)|false", "-webkit-mask:linear-gradient(#0000,#0000) no-repeat|false",
                "mask-image:linear-gradient(to right,rgba(0,0,0,0) 0%,rgba(0,0,0,0) 100%)|false",
                "mask-image:radial-gradient(circle,transparent,#fff0)|false",
                "mask-image:linear-gradient(transparent,transparent),linear-gradient(#0000,#0000)|false",
                "mask:linear-gradient(#000,#000);mask-image:linear-gradient(transparent,transparent)|false",
                "mask-image:linear-gradient(transparent,transparent);mask-image:bogus|false",
                "mask-image:linear-gradient(#000 80%,transparent)|true", "-webkit-mask-image:linear-gradient(#000 80%,transparent)|true",
                "mask-image:linear-gradient(transparent,transparent);mask-image:none|true",
                "mask-image:linear-gradient(transparent,transparent);mask:none|true",
                "mask-image:linear-gradient(transparent,transparent),url(a.png)|true",
                "mask-image:linear-gradient(transparent,transparent),none|true", "mask-image:url(a.png)|true",
                "mask-image:linear-gradient(transparent,var(--a))|true", "mask-image:linear-gradient(transparent,)|true",
                "mask:linear-gradient(transparent,transparent) luminance|false",
                "mask-image:linear-gradient(transparent,transparent);mask-mode:luminance|false"})
        @DisplayName("a mask that lets nothing through hides the element")
        void maskThatLetsNothingThrough(String css, boolean seen) {
            assertEquals(seen, mail("<div style='" + css + "'>TEXT</div><p>KEPT</p>").contains("TEXT"));
            assertEquals(seen, mail("<style>.a{" + css + "}</style><span class=a>TEXT</span><p>KEPT</p>").contains("TEXT"));
        }

        @Test
        @DisplayName("a rule that takes back a minimum by the window hides the text again")
        void minimumByTheWindowTakenBack() {
            assertTrue(mail("<div style='contain:strict;min-height:50vh'>TEXT</div>").contains("TEXT"));
            assertFalse(mail("<style>.a{min-height:0!important}</style><div class=a style='contain:strict;min-height:50vh'>TEXT</div>KEPT")
                    .contains("TEXT"));
            assertFalse(mail("<style>.a{contain:strict;min-height:50vh}.a{min-height:0}</style><div class=a>TEXT</div>KEPT").contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource({"float:left;contain:strict;height:50px,false", "position:absolute;contain:strict;height:50px,false",
                "display:inline-block;contain:strict;height:50px,false", "float:left;contain:strict;height:50px;width:100%,true",
                "float:left;contain:strict;height:50px;min-width:50px,true", "float:left;contain:strict;contain-intrinsic-size:90px 50px,true",
                "float:left;contain:strict;contain-intrinsic-size:0 50px,false"})
        @DisplayName("a box as wide as its text has no width where the text does not count")
        void widthByContainment(String css, boolean seen) {
            assertEquals(seen, mail("<div style='" + css + "'>TEXT</div><p>KEPT</p>").contains("TEXT"));
            assertEquals(seen, mail("<style>.a{" + css + "}</style><div class=a>TEXT</div><p>KEPT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {".a{min-height:0!important}|false", "@supports (gap:1px 2px){.a{min-height:0!important}}|false",
                ".a{min-height:0}|true", ".a{min-height:var(--m)!important}|false", ".a{min-block-size:0!important}|false",
                ".a{all:unset!important}|false", ".a{min-height:30px!important}|true", ".a{min-width:0!important}|true",
                ".b{min-height:0!important}|true", "@layer x,y;@layer x{.a{min-height:0!important}}@layer y{.a{min-height:20px!important}}|false"})
        @DisplayName("a minimum counts only where no rule sets another for the element, or may")
        void minimumOfAnotherRule(String css, boolean seen) {
            String after = "TEXT</div><p>KEPT</p>";
            assertEquals(seen, mail("<style>" + css + "</style><div class=a style='height:0;overflow:hidden;min-height:20px'>" + after)
                    .contains("TEXT"));
            assertEquals(seen, mail("<style>" + css + "</style><div style='background:#000'><div class=a style='height:1px;min-height:20px;"
                    + "background:#fff;color:#000'>" + after).contains("TEXT"));
            String rule = "<style>.a{height:0;overflow:hidden;min-height:20px}" + css;
            assertEquals(seen && !css.equals(".a{min-height:0}"), mail(rule + "</style><div class=a>" + after).contains("TEXT"));
            assertFalse(mail(rule + "</style><div class=a style='min-height:0!important'>" + after).contains("TEXT"));
            assertFalse(mail(rule.replace("0;overflow:hidden", "0!important;overflow:hidden!important") + "</style><div class=a style='all:unset'>"
                    + after).contains("TEXT"));
            assertEquals(seen, mail(rule + "</style><div class=a style='min-height:20px'>" + after).contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"<div style='width:0'><div style='width:0;overflow:hidden;min-width:100%'>TEXT</div></div>",
                "<div style='float:left'><div style='width:0;overflow:hidden;min-width:100%'>TEXT</div></div>",
                "<div style='display:inline-block'><div style='width:0;overflow:hidden;min-width:100%'>TEXT</div></div>",
                "<div style='position:absolute'><div style='width:0;overflow:hidden;min-width:100%'>TEXT</div></div>",
                "<div style='font-size:0'><div style='height:0;overflow:hidden;min-height:5em'><span style='font-size:16px'>TEXT</span></div></div>",
                "<div style='font-size:0;height:0;overflow:hidden;min-height:5em'><span style='font-size:16px'>TEXT</span></div>",
                "<div style='background:#000'><div style='height:1px;min-height:5em;font-size:0;background:#fff'>"
                        + "<span style='color:#000;font-size:16px'>TEXT</span></div></div>"})
        @DisplayName("a minimum measured on the parent, the font or the text does not make room for certain")
        void minimumInOtherUnits(String body) {
            assertFalse(mail(body + "<p>KEPT</p>").contains("TEXT"));
        }

        @Test
        @DisplayName("a gradient without a size that repeats blanks the box, also when a rule or a block that may not apply sets the size")
        void gradientWithoutSize() {
            String text = "<div class=a style='background-color:#222;background-image:linear-gradient(red,blue);color:#fff'>TEXT</div><p>KEPT</p>";
            assertTrue(mail("<style>.a{background-size:50%}</style>" + text).contains("TEXT"));
            assertFalse(mail("<style>.a{background-size:0}</style>" + text).contains("TEXT"));
            assertFalse(mail("<style>@supports (gap:bogus){.a{background-size:0}}</style>" + text).contains("TEXT"));
        }

        @Test
        @DisplayName("a box without a height gives the ones around it none, so the text in it is on none of their backgrounds")
        void boxWithoutHeight() {
            assertFalse(mail("<div style='background:#000'><div style='height:0;color:#fff'>TEXT</div></div><p>KEPT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|',
                   value = {"background:#fff|#000|.w{background-color:#000}", "background:#fff|#000|.w{background-color:#000!important}",
                           "background:#fff|#000|.w{color:#fff}", "background:#fff|#000|.w{-webkit-text-fill-color:#fff}",
                           "background:#000|#fff|.w{background-color:#fff!important}@supports (gap:other){.w{background-color:#000!important}}",
                           "background:#000|#fff|.w{background-color:#000!important}@supports (gap:other){.w{background-color:#fff!important}}",
                           "background:#fff|#000|.w{color:#fff!important}@supports (gap:other){.w{color:#000!important}}",
                           "background:#fff|#000|.w{background-image:linear-gradient(#000,#000)}"})
        @DisplayName("each colour a block that may not apply sets, for the text or behind it, is one the reader can get")
        void unknownColours(String own, String colour, String unknown) {
            String text = "' class=w>TEXT</div>";
            String css = "<style>.w{" + own + ";color:" + colour + "}@supports (gap:bogus){" + unknown + "}</style>";
            assertFalse(mail(css + "<div style='" + text + "<p>KEPT</p>").contains("TEXT"));
            String apart = css.replace("#000", "#123456").replace("#fff", "#eeddcc");
            assertTrue(
                    mail(css + "<div class=w style='color:#808080!important;-webkit-text-fill-color:#808080!important'>TEXT</div>").contains("TEXT"),
                    "far from each of them");
            assertFalse(mail(apart + "<div style='" + text).contains("TEXT"));
            assertFalse(mail("<style>.i{-webkit-text-fill-color:initial}@supports (gap:x){.i{-webkit-text-fill-color:inherit}"
                    + ".o{-webkit-text-fill-color:#000}}</style><div class=o style='background:#000;color:#fff'><p class=i>TEXT</p></div>")
                    .contains("TEXT"));
        }

        @Test
        @DisplayName("what is around an element stays a possible background, however far up, while its own is not certain")
        void unknownBackgroundInside() {
            String css = "<style>@supports (gap:bogus){.w{background:#fff}}</style><div style='background:#000;color:%s'>";
            for (String colour : List.of("#000", "#fff")) {
                assertFalse(mail(css.formatted(colour) + "<div class=w>TEXT</div></div><p>KEPT</p>").contains("TEXT"));
                assertFalse(mail(css.formatted(colour) + "<div class=w><div><span>TEXT</span></div></div></div><p>KEPT</p>").contains("TEXT"));
                assertTrue(mail(css.formatted(colour) + "<div class=w><div style='background:#777'>TEXT</div></div></div>").contains("TEXT"));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"background-color:rgba(255,255,255,.5)", "background-clip:text"})
        @DisplayName("what is around an element shows where such a block takes its own background off the text")
        void unknownBlockUncoversTheBackground(String unknown) {
            String text = "<div class=w style='background:#000;color:#fff'>TEXT</div><p>KEPT</p>";
            assertTrue(mail(text).contains("TEXT"));
            assertFalse(mail("<style>@supports (gap:bogus){.w{" + unknown + "!important}}</style>" + text).contains("TEXT"));
        }

        @Test
        @DisplayName("more colours than are told apart hide the text")
        void manyUnknownColours() {
            for (int count : List.of(10, 40)) {
                StringBuilder css = new StringBuilder("<style>");
                for (int i = 0; i < count; i++) {
                    css.append("@supports (gap:x%d){.w{background-color:rgb(%d,0,0)}}".formatted(i, 6 * i));
                }
                assertEquals(count == 10, mail(css + "</style><div class=w style='color:#0f0'>TEXT</div>").contains("TEXT"));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"lab(100 0 0)", "lab(100% 0 none)", "lch(100 0 40deg)", "oklab(1 0 0)", "oklch(1 0 0)", "OKLCH(99.9% 0 .2turn)",
                "color(srgb 1 1 1)", "color(srgb-linear 100% 100% 100%)", "color(display-p3 1 1 1/1)", "hwb(0 100% 0%)", "hsl(0 0% 100%/.99)",
                "Canvas", "window", "Field", "light-dark(#fff,#000)", "var(--none,#fff)", "var(--none,var(--other,white))",
                // Any colour, as far as is known here.
                "color-mix(in srgb,#fff,#fff)", "rgb(from #fff r g b)", "rgb(calc(255) 255 255)", "color(xyz 1 1 1)",
                "contrast-color(#000)", "if(else:#fff)", "alpha(from #fff/1)", "--own(#fff)", "var(--none,color-mix(in srgb,red,red))", "Highlight"})
        @DisplayName("mail: a white in any notation, and a colour that can be any, on white or behind white")
        void computedColours(String colour) {
            for (String property : List.of("color", "-webkit-text-fill-color")) {
                assertFalse(mail("<p style='" + property + ":" + colour + "'>TEXT</p>").contains("TEXT"), property);
            }
            for (String property : List.of("background", "background-color")) {
                assertFalse(
                        mail("<div style='background:#000;color:#fff'><p style='" + property + ":" + colour + "'>TEXT</p></div>").contains("TEXT"),
                        property);
                assertFalse(mail("<div style='background:#000;color:#fff'><p style='" + property + ":" + colour
                        + "!important;background-color:#000'>TEXT</p></div>").contains("TEXT"), property);
            }
            // A page may be laid out by style sheets that are not read.
            assertTrue(page("<p style='background:#fff;color:" + colour + "'>TEXT</p>").contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"<p style='color:windowtext'>TEXT</p>", "<p style='color:CanvasText;background:Canvas'>TEXT</p>",
                "<p style='color:oklch(0.21 0.034 264.665)'>TEXT</p>",
                "<p style='background:oklch(0.546 0.245 262.881);color:oklch(1 0 0)'>TEXT</p>",
                "<p style='color:lab(20% 0 0);background:lab(98% 0 0)'>TEXT</p>", "<p style='color:hwb(210 10% 60%)'>TEXT</p>",
                "<p style='background:light-dark(#fff,#111);color:light-dark(#111,#fff)'>TEXT</p>", "<p style='color:var(--ink,#444)'>TEXT</p>",
                "<style>:root{--ink:#333;--paper:#fff}body{color:var(--ink);background:var(--paper)}</style><p>TEXT</p>",
                "<style>:root{--brand:#05f;--on:#fff}a{background:var(--brand);color:var(--on)}</style><a href=x>TEXT</a>",
                "<style>.card{--ink:#333}.card p{color:var(--ink)}</style><div class=card><p>TEXT</p></div>",
                "<div style='background:url(hero.jpg),#111;color:#fff'>TEXT</div>",
                "<style>:root{--brandColor:#000}.Hero--Large{margin:0}.sm\\:flex{display:flex}.x{width:1px\\9}</style>"
                        + "<p style='background:#fff;color:var(--brandColor)'>TEXT</p>",
                "<style>:root{--ink:#111}.w-1\\/2{width:50%}.bg-\\[var\\(--ink\\)\\]{margin:0}</style><p style='color:var(--ink)'>TEXT</p>",
                "<style>:root{--inkDark:#111}p{--inkDark:#222;color:var(--inkDark)}</style><p style='color:var( --inkDark)'>TEXT</p>",
                "<style>.bg-slate-900{--tw-bg-opacity:1;background-color:rgb(15 23 42 / var(--tw-bg-opacity))}"
                        + ".text-white{--tw-text-opacity:1;color:rgb(255 255 255 / var(--tw-text-opacity))}"
                        + ".md\\:p-4{padding:4px}</style><div class='bg-slate-900 text-white'>TEXT</div>",
                "<style>.bg{background-color:rgb(15 23 42/var(--tw-bg-opacity,1));color:rgb(255 255 255/var(--tw-text-opacity,1))}</style>"
                        + "<div class=bg>TEXT</div>",
                "<div style='--n:15 23 42;background:rgb(var(--n));color:#fff'>TEXT</div>",
                "<style>:root{--h:210;--s:50%}</style><p style='color:hsl(var(--h) var(--s) 20%)'>TEXT</p>",
                "<p style='--r:10;--g:20;color:rgb(var(--r) var(--g) 30)'>TEXT</p>",
                "<p style='--h:210;--s:50%;--l:20%;color:hsl(var(--h) var(--s) var(--l))'>TEXT</p>",
                "<style>.a{--h:210;--s:50%;color:hsl(var(--h),var(--s),20%)}</style><p class=a>TEXT</p>",
                "<style>:root{color-scheme:light dark}</style><meta name=color-scheme content='Light Dark'><p style='color:canvastext'>TEXT</p>"})
        @DisplayName("mail: text in a colour that is worked out is kept where it is seen")
        void computedColoursSeen(String body) {
            assertTrue(mail(body).contains("TEXT"), body);
        }

        @ParameterizedTest
        @ValueSource(strings = {"<p style='--c:#fff;color:var(--c,#000)'>TEXT</p>",
                "<style>:root{--c:#000}p{--c:#fff}</style><p style='color:var(--c)'>TEXT</p>",
                "<style>p{--c:#fff!important;--c:#000}</style><p style='color:var(--c)'>TEXT</p>",
                "<style>@supports (gap:x y){p{--c:#fff}}</style><p style='color:var(--c,#000)'>TEXT</p>",
                "<style>:root{--c:#000}</style><p style='color:var(--C,#fff)'>TEXT</p>",
                "<style>:root{--c:#000}p{--c: }</style><div style='color:#fff'><p style='color:var(--c)'>TEXT</p></div>",
                "<style>b{--c:#000}</style><div style='color:#fff'><p style='color:var(--c)'>TEXT</p></div>",
                "<style>@property --c{syntax:\"*\";inherits:false;initial-value:#fff}</style><p style='color:var(--c,#000)'>TEXT</p>",
                "<style>p{--c:var(--d)}p{--d:var(--c)}</style><p style='color:var(--c,#000)'>TEXT</p>",
                "<p style='--\\63:#fff;color:var(--c,#000)'>TEXT</p>",
                "<p style='color-scheme:dark;color:canvastext'>TEXT</p>", "<p style='COLOR-SCHEME:DARK;color:canvastext'>TEXT</p>",
                "<style>:root{--s:dark;color-scheme:var(--s)}</style><p style='color:canvastext'>TEXT</p>",
                "<meta name='COLOR-SCHEME' content='DARK'><p style='color:canvastext'>TEXT</p>",
                "<style>:root{color-scheme:dark!important;color-scheme:light}</style><p style='color:canvastext'>TEXT</p>",
                "<style>:root{color-scheme:light;color-scheme:only dark}</style><p style='color:canvastext'>TEXT</p>",
                "<style>:root{--n:255}</style><p style='color:rgb(var(--n),255,255)'>TEXT</p>",
                "<style>p{background:rgb(var(--n,0) 0 0)}</style><p>TEXT</p>", "<style>p{background:rgb(from #000 r g b)}</style><p>TEXT</p>",
                "<style>:root{--n:0}p{--n:255}</style><p style='color:rgb(var(--n) var(--n) var(--n))'>TEXT</p>",
                "<style>:root{--n:255 255 255}</style><p style='color:rgb(var(--n)/var(--o,1))'>TEXT</p>",
                "<p style='--o:.02;color:rgb(0 0 0/var(--o))'>TEXT</p>",
                "<div style='color:#fff'><p style='--o:1;color:rgb(0 0 0/var(--p))'>TEXT</p></div>",
                "<style>:root{--a:var(--b);--b:var(--a)}</style><p style='color:rgb(var(--a),0,0)'>TEXT</p>",
                "<style>:root{--a:var(--a) var(--a)}</style><p style='color:rgb(var(--a))'>TEXT</p>",
                "<style>:root{--C:#000}</style><div style='color:#fff'><p style='color:var(--c)'>TEXT</p></div>",
                "<div style='color:#fff'><p style='--C:#000;color:var(--c)'>TEXT</p></div>",
                "<style>p{--\\43:#fff}</style><p style='color:var(--C,#000)'>TEXT</p>",
                "<style>p{\\2d-c:#fff}</style><p style='color:var(--c,#000)'>TEXT</p>",
                "<style>@pr\\6fperty --c{syntax:\"*\";inherits:false;initial-value:#fff}</style><p style='color:var(--c,#000)'>TEXT</p>",
                "<style>:root{--C:#fff;--c:#000}</style><p style='color:var(--C)'>TEXT</p>",
                "<style>:root{--C:#fff}</style><div style='--c:#000'><p style='color:VAR( --C)'>TEXT</p></div>",
                "<style>:root{--c:#000}p{--c/**/:;}</style><p style='color:var(--c)'>TEXT</p>",
                "<p style='color-scheme:dark;color:light-dark(#000,#fff)'>TEXT</p>",
                "<p style='color:rgb(255,255,255'>TEXT</p>", "<p style='color:#fff;background:#000;background:lab(100 0 0'>TEXT</p>",
                "<p style='background:url(hero.jpg),#000;color:#000'>TEXT</p>",
                "<div style='background:#000'><p style='color:#fff;--a:currentcolor;background-color:rgba(0,0,0,.05);"
                        + "background:var(--a)'>TEXT</p></div>",
                "<style>p{background:#fff!important}</style><div style='background:#000'><p style='background:var(--c)!important'>TEXT</p></div>",
                "<p style='background:linear-gradient(oklab(0.23 -0.21 0.32),hsl(0 0% 0%/none))'>TEXT</p>",
                "<style>div{-webkit-text-fill-color:var(--c)}p{--c:#000}</style><div><p style='color:#fff'>TEXT</p></div>"})
        @DisplayName("mail: each value a variable can have counts, and a function the end closes")
        void variables(String body) {
            assertFalse(mail(body).contains("TEXT"), body);
        }

        @ParameterizedTest
        @ValueSource(strings = {"<p style='background:currentcolor'>TEXT</p>", "<p style='background-color:currentcolor;color:#123'>TEXT</p>",
                "<style>p{background:currentcolor}</style><p>TEXT</p>",
                "<div style='background:#000'><p style='color:rgba(0,0,0,.5)'>TEXT</p></div>",
                "<div style='background:#444'><p style='color:rgba(0,0,0,.06)'>TEXT</p></div>",
                "<div style='background:url(hero.jpg)'><p style='background:rgba(0,0,0,.97);color:#000'>TEXT</p></div>",
                "<p><font color=ffffff>TEXT</font></p>", "<p><font color=fffffff>TEXT</font></p>", "<p><font color=ffffffff>TEXT</font></p>",
                "<p><font color='#fffffff'>TEXT</font></p>", "<p><font color=' #FFFFFFFFF '>TEXT</font></p>",
                "<p><font color='#00ff00ff00ff'>TEXT</font></p>", "<p><font color=0ff0ff0ff>TEXT</font></p>",
                "<div style='background:#ff0'><font color=ffffffzz>TEXT</font></div>", "<table><tr><td bgcolor=0000000>TEXT</td></tr></table>",
                "<table><tr><td bgcolor=' '>TEXT</td></tr></table>",
                "<body text=fffffff><p>TEXT</p></body>", "<table><tr><td bgcolor=000000>TEXT</td></tr></table>",
                "<body text='#ffffff'><p>TEXT</p></body>", "<body link='#ffffff'><a href=x>TEXT</a></body>"})
        @DisplayName("mail: a background in the colour of the text, and a translucent colour over what is behind it")
        void mixedColours(String body) {
            assertFalse(mail(body).contains("TEXT"), body);
        }

        @ParameterizedTest
        @CsvSource(ignoreLeadingAndTrailingWhitespace = false, value = {"#FFF;#fff", "#FfF;#fff", "#fff;#fff", "#FFFFFF;#fff", "White;#fff",
                "Red;#f00", " #FFF ;#fff", "FFF;#0f0f0f", "\uD83D\uDE00fffffff;#00ffff", "\uD83D\uDE00ff;#00ff00"}, delimiter = ';')
        @DisplayName("mail: the colour of an attribute is read in any case")
        void legacyColours(String colour, String same) {
            String other = same.equals("#fff") ? "#000" : "#fff";
            for (String body : List.of("<div style='background:%2$s'><font color='%1$s'>TEXT</font></div>",
                    "<table><tr><td bgcolor='%1$s'><p style='color:%2$s'>TEXT</p></td></tr></table>",
                    "<body style='background:%2$s' text='%1$s'><p>TEXT</p></body>",
                    "<body style='background:%2$s' link='%1$s'><a href=x>TEXT</a></body>")) {
                assertFalse(mail(body.formatted(colour, same)).contains("TEXT"), body);
                assertTrue(mail(body.formatted(colour, other)).contains("TEXT"), body);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"linear-gradient(to nowhere,#fff,#fff)", "linear-gradient(foo,red,blue)", "linear-gradient(to left right,red,blue)",
                "linear-gradient(to,red,blue)", "linear-gradient(left,red,blue)", "linear-gradient(red foo,blue)", "linear-gradient(red,#ggg)",
                "linear-gradient(red,blue,foo)",
                "linear-gradient(circle,red,blue)", "radial-gradient(to left,red,blue)", "radial-gradient(circle at,red,blue)",
                "radial-gradient(circle circle,red,blue)", "conic-gradient(from left,red,blue)", "conic-gradient(at foo,red,blue)",
                "linear-gradient(red,10%,20%,blue)", "linear-gradient(red,blue,10%)", "linear-gradient(10%,red,blue)",
                "linear-gradient(to left,10%,red,blue)",
                "linear-gradient(10% red,blue)", "linear-gradient(red 1px 2px 3px,blue)", "linear-gradient(red 10deg,blue)",
                "linear-gradient(red,10deg,blue)", "linear-gradient(0px,red,blue)", "linear-gradient(to left)",
                "radial-gradient(45deg,red,blue)", "radial-gradient(red 10deg,blue)", "radial-gradient(circle 10px 20px,red,blue)",
                "radial-gradient(circle 50%,red,blue)", "radial-gradient(50%,red,blue)", "radial-gradient(ellipse 10px,red,blue)",
                "radial-gradient(-10px,red,blue)", "radial-gradient(10px -5%,red,blue)", "radial-gradient(circle -10px at top,red,blue)",
                "conic-gradient(45deg,red,blue)", "conic-gradient(red 10px,blue)", "conic-gradient(red,10px,blue)", "conic-gradient(red 0px,blue)",
                "conic-gradient(from 10%,red,blue)", "conic-gradient(at 45deg,red,blue)"})
        @DisplayName("a gradient a browser drops leaves the background of the rule")
        void droppedGradient(String gradient) {
            for (String property : List.of("background", "background-image")) {
                String html = "<style>.c{background:#fff}</style><div style='background:#000'><div class=c style='color:#fff;" + property + ":"
                        + gradient + "'>TEXT</div></div>";
                assertFalse(mail(html).contains("TEXT"), html);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"linear-gradient(to left,red,blue)", "linear-gradient(to top right,red,blue)", "linear-gradient(45deg,red,blue)",
                "linear-gradient(0,red 10%,blue 20% 30%)", "linear-gradient(.25turn,red,50%,blue)", "repeating-linear-gradient(red,blue 20px)",
                "radial-gradient(circle,red,blue)", "radial-gradient(closest-side ellipse at 10px 20%,red,blue)",
                "radial-gradient(at top,red,blue)", "radial-gradient(10px 20px at center,red,blue)",
                "conic-gradient(from 45deg at left top,red,blue)",
                "conic-gradient(at 0 0,red,blue)", "-webkit-linear-gradient(left,red,blue)",
                "linear-gradient(red 10vmax,blue)", "linear-gradient(red -10%,30px,blue 10px 50%,0,red)", "linear-gradient(-1rad,red,blue)",
                "linear-gradient(100grad,rgb(200,0,0),hsl(10 90% 40%) 50%)", "LINEAR-GRADIENT(TO RIGHT BOTTOM,RED,BLUE)",
                "radial-gradient(10px at top,red,blue)", "radial-gradient(0 at 0 0,red,blue)", "radial-gradient(10px circle at 50% 50%,red,blue)",
                "radial-gradient(circle farthest-corner,red,blue)", "radial-gradient(ellipse 50% 20px,red,blue)",
                "radial-gradient(50% 50% at center,red,10%,blue)", "radial-gradient(at -10px 120%,red,blue)",
                "radial-gradient(circle at left 10px top 20%,red,blue)", "conic-gradient(red 10%,blue 20% 50%)", "conic-gradient(red,30%,blue)",
                "conic-gradient(from 0 at 10px 20%,red 0,blue)", "conic-gradient(from .5turn,red,blue)",
                "-webkit-radial-gradient(circle,red,blue)"})
        @DisplayName("a gradient a browser draws is one that lies behind the text")
        void drawnGradient(String gradient) {
            String html = "<style>.c{background:#fff}</style><div class=c style='color:#fff;background:" + gradient + "'>TEXT</div>";
            assertTrue(mail(html).contains("TEXT"), html);
        }

        @ParameterizedTest
        @ValueSource(strings = {"<body bgcolor='#000000' text='#ffffff' link='#ffcc00' vlink='#ff9900'><p>TEXT <a href=x>LINK</a></p></body>",
                "<body bgcolor=000000 text=ffffff><p>TEXT <a href=x style='color:#fff'>LINK</a></p></body>",
                "<style>body{color:#fff}</style><body bgcolor=black text=black><p>TEXT <a href=x>LINK</a></p></body>",
                "<div style='background:url(hero.jpg)'><p style='background:rgba(0,0,0,.6);color:#fff'>TEXT LINK</p></div>",
                "<div style='background:#000'><p style='color:rgba(255,255,255,.7)'>TEXT LINK</p></div>",
                "<div style='background:currentcolor'><p style='color:#fff'>TEXT LINK</p></div>",
                "<body bgcolor=0000000 text=fffffff link=ffcc000><p>TEXT <a href=x>LINK</a></p></body>",
                "<table bgcolor=''><tr><td bgcolor=transparent><font color=''>TEXT LINK</font></td></tr></table>",
                "<table bgcolor='#ffffff'><tr><td><font color=windowtext>TEXT LINK</font></td></tr></table>"})
        @DisplayName("mail: the colours of the body, weaker than any style")
        void bodyColours(String body) {
            assertTrue(mail(body).contains("TEXT"), body);
            assertTrue(mail(body).contains("LINK"), body);
        }

        @ParameterizedTest
        @ValueSource(strings = {".t{color:#000}|<div style='background:#fff;color:#fff'><p class=t>TEXT</p></div>",
                ".t{color:#333}|<div style='background:#222;color:#fff'><div style='background:#fff'><p class=t>TEXT</p></div></div>",
                "p{color:#222}|<div style='background:#222;color:#fff'><div style='background:#fff'><p>TEXT</p></div></div>",
                "td{color:#333}|<div style='background:#222;color:#fff'><table><tr><td style='background:#fff'>TEXT</td></tr></table></div>",
                "td{color:#333}|<div style='background:#222;color:#fff'><table><tr><td bgcolor=#ffffff>TEXT</td></tr></table></div>",
                "a{color:#0066cc}|<div style='background:#222;color:#fff'><div style='background:#fff'><a href=x>TEXT</a></div></div>",
                ".h{background-color:#222}.t{color:#fff}|<div class=h><p class=t>TEXT</p></div>"})
        @DisplayName("the colour a rule gives a text is the one it has, not that of what is around it")
        void colourByRule(String mail) {
            String[] parts = mail.split("\\|");
            assertTrue(mail("<style>" + parts[0] + "</style>" + parts[1]).contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"@supports (gap:bogus){.t{color:#000}}", "@media (min-width:1px){.t{color:#000}}", "@media print{.t{color:#000}}",
                ".t:hover{color:#000}", ".t{color:#000}#i{color:#fff}", ".t{color:#fff!important}.t{color:#000}", ".u{color:#000}",
                "@layer a{.t{color:#000}}@layer b{.t{color:#fff}}", "@layer b{.t{color:#fff}}@layer a{.t{color:#000}}",
                "@layer a{.t{color:#000}}.t{color:#fff}", ".t{color:#000}@layer a{.t{color:#fff!important}}", ".t{color:bogus}",
                ".t{color:inherit}", ".t{color:#fff}"})
        @DisplayName("a rule that may not apply, is not read or does not win shows no text")
        void colourByRuleThatDoesNotCount(String rules) {
            assertFalse(mail("<style>" + rules + "</style><div style='background:#fff;color:#fff'><p class=t id=i>TEXT</p></div><p>KEPT</p>")
                    .contains("TEXT"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"linear-gradient(", "linear-gradient( ) red", "linear-gradient()", "linear-gradient(,", "url(", "url(\\", "rgb(", "#",
                "-webkit-gradient(", "-webkit-gradient(linear,", "-webkit-gradient(linear,x,y,from(", "radial-gradient(red", ")", "/", "0 0/", ",",
                "image-set(", "linear-gradient(red,blue"})
        @DisplayName("a background that is broken off, in any place and any mode, is read to its end")
        void brokenBackground(String value) {
            for (String property : List.of("background", "background-image", "background-color", "background-size", "background-position",
                    "background-position-x", "background-repeat", "background-clip", "color", "-webkit-text-fill-color")) {
                for (String end : List.of("", ";color:red", "!important", ") red", ",")) {
                    String declared = property + ":" + value + end;
                    String text = "<p>KEPT</p><div class=a>x</div><div style='" + declared + "'>x</div>";
                    for (String css : List.of(".a{" + declared + "}", "@supports (gap:x){.a{" + declared + "}}", ".a{" + declared)) {
                        assertTrue(mail("<style>" + css + "</style>" + text).contains("KEPT"), declared);
                        for (HiddenContentFilter.Mode mode : HiddenContentFilter.Mode.values()) {
                            Document doc = Jsoup.parse("<style>" + css + "</style>" + text);
                            HiddenContentFilter.removeHidden(doc, mode);
                            assertTrue(doc.text().contains("KEPT"), declared);
                        }
                    }
                }
            }
        }

        @Test
        @DisplayName("a doubtful display or position counts only when it can win over the element's own")
        void unknownKindAndInlineStyle() {
            String css = "<style>.k{content-visibility:hidden}@supports (gap:bogus){.s{display:block}.t{position:absolute}.i{display:block!important}}</style>";
            String text = "<span class='k %s' style='%s'>TEXT</span>";
            for (String shown : List.of("s|display:inline", "s|display:inline!important", "i|display:inline!important", "t|position:static")) {
                assertTrue(mail(css + text.formatted((Object[]) shown.split("\\|"))).contains("TEXT"), shown);
            }
            for (String hidden : List.of("s|color:red", "i|display:inline", "t|display:inline")) {
                assertFalse(mail(css + text.formatted((Object[]) hidden.split("\\|"))).contains("TEXT"), hidden);
            }
        }

        @Test
        @DisplayName("a shorthand of a rule takes the colour behind the text away too, and a picture far off the text does not show it")
        void backgroundShorthandOfRules() {
            String white = "<p class=a style='background-color:#000;color:#fff'>TEXT</p>";
            assertFalse(mail("<style>.a{background:none!important}</style>" + white).contains("TEXT"));
            assertTrue(mail("<style>.a{background:none}</style>" + white).contains("TEXT"));
            String far = "<p style='color:transparent;background:linear-gradient(red,blue) 5000px 0 %s text'>TEXT</p>";
            assertFalse(mail(far.formatted("no-repeat")).contains("TEXT"));
            assertTrue(mail(far.formatted("repeat")).contains("TEXT"));
        }

        @Test
        @DisplayName("nor does such a block win over what an element says itself, but with !important")
        void unknownBlockAndInlineStyle() {
            String css = "<style>@supports (gap:bogus){.n{display:none;font-size:0}.i{font-size:0!important}.s{font-size:14px!important;display:block}}</style>";
            assertTrue(mail(css + "<p class=n style='display:block;font-size:14px'>TEXT</p>").contains("TEXT"));
            assertFalse(mail(css + "<p class=i style='font-size:14px'>TEXT</p>").contains("TEXT"));
            assertFalse(mail(css + "<p class=s style='font-size:0'>TEXT</p>").contains("TEXT"));
            assertFalse(mail(css + "<p class=s hidden>TEXT</p>").contains("TEXT"));
            assertFalse(mail(css + "<style>@supports (gap:bogus){.w{background:#000}}</style>"
                    + "<div style='background:#fff'><p class=w style='color:#fff'>TEXT</p></div>").contains("TEXT"));
            String inherits = "<style>@supports (gap:bogus){.w{color:inherit;font-size:1em}}</style><div style='color:transparent;font-size:0'>";
            assertTrue(mail(inherits + "<p class=w style='color:#333;font-size:14px'>TEXT</p></div>").contains("TEXT"));
            assertFalse(mail(inherits + "<p class=w>TEXT</p></div>").contains("TEXT"));
            String kind = "<style>.k{content-visibility:hidden}</style><span class='k s'>TEXT</span>";
            assertTrue(mail(kind).contains("TEXT"), "it hides boxes only");
            assertFalse(mail(css + kind).contains("TEXT"), "and this may be one");
        }

        @Test
        @DisplayName("of a block and its opposite one applies, in the layouts newsletters use")
        void newsletterLayouts() {
            String css = """
                    <style>.ms,.moz,.new{display:none}
                    @supports (-ms-ime-align:auto){.ms{display:block}.all{display:none}}
                    @supports (-moz-appearance:none){.moz{display:block}.all{display:none}}
                    @supports not (-ms-ime-align:auto){.edge{display:none}}
                    @supports (display:grid) and (not (display:-ms-grid)){.new{display:block}.old{display:none}}
                    @media (prefers-color-scheme:dark){.light{display:none}}
                    @media only screen and (min-width:480px){.mj-column-per-50{width:50%}}
                    @supports (-webkit-overflow-scrolling:touch) and (color:#ffff){.desk{display:none}}
                    </style>""";
            String out = mail(css + "<p class=all>ALL</p><p class=new>NEW</p><p class=light>LIGHT</p><p class='desk mj-column-per-50'>DESK</p>"
                    + "<p class=ms>GONE</p><p class=moz>GONE</p><p class=edge>GONE</p><p class=old>GONE</p>");
            for (String kept : List.of("ALL", "NEW", "LIGHT", "DESK")) {
                assertTrue(out.contains(kept), kept);
            }
            assertFalse(out.contains("GONE"), out);
        }

        @ParameterizedTest
        @ValueSource(strings = {".x{display:none}.x{display:block!important}", ".x{display:none}.x{display:block}",
                ".x{display:none}p.x{display:unset}",
                "p{display:none}#i{display:block}", "@layer{#i{display:none}}p{display:block}",
                "@layer a{.x{display:none}}@layer a{#i{display:block}}"})
        @DisplayName("a stronger display wins over display:none")
        void displayWins(String css) {
            assertTrue(mail("<style>" + css + "</style><p class=x id=i>KEPT</p>").contains("KEPT"), css);
        }

        @ParameterizedTest
        @ValueSource(strings = {".x{display:block}.x{display:none}", ".x{display:none!important}#i{display:block}",
                ".x{display:none}p{display:block}",
                ".x{display:none;opacity:0}.x{display:block}", ".x{display:none}.x{display:bogus}", ".x{display:none}.x{display:revert-layer}",
                ".x{display:none}@media (max-width:600px){.x{display:block!important}}", ".x{display:none}.x:hover{display:block}",
                ".x{display:none}.x{display:block}.x{visibility:hidden}",
                "@layer a{.x{display:none}}@layer b{#i{display:block}}", "@layer b{#i{display:block}}@layer a{.x{display:none}}",
                "@layer{.x{display:none}}@layer{#i{display:block}}",
                "@layer a{.x{display:none!important}}@layer b{#i{display:block!important}}",
                "@layer a{p{display:none}#i{display:block}}@layer b{.x{display:none}}",
                "@layer a{.x{display:none}@layer b{#i{display:block}}}"})
        @DisplayName("a weaker one, or one that does not apply, does not")
        void displayLoses(String css) {
            assertFalse(mail("<style>" + css + "</style><p class=x id=i>INJECTED</p>").contains("INJECTED"), css);
        }

        @Test
        @DisplayName("of very many layers the last ones are not told apart: what hides stands there, and a rule outside them wins")
        void manyLayers() {
            StringBuilder css = new StringBuilder("<style>");
            for (int i = 0; i < 80; i++) {
                css.append("@layer l").append(i).append("{b{color:red}}");
            }
            String hidden = "@layer y{.x{display:none}}@layer z{#i{display:block}}";
            String text = "</style><p class=x id=i>TEXT</p>";
            assertFalse(mail(css + hidden + text).contains("TEXT"));
            assertFalse(mail(css + "@layer z{#i{display:block}}@layer y{.x{display:none}}" + text).contains("TEXT"));
            assertFalse(mail(css + "@layer l1{#i{display:block}}@layer y{.x{display:none}}" + text).contains("TEXT"));
            assertFalse(mail(css + "@layer l1{.x{display:none}}@layer y{#i{display:block}}" + text).contains("TEXT"));
            assertTrue(mail(css + hidden + "p{display:block}" + text).contains("TEXT"));
        }

        @Test
        @DisplayName("an inline display wins over a rule's, and any declared one over the hidden attribute")
        void hiddenAttribute() {
            String css = "<style>.n{display:none}.i{display:none!important}.b{display:block}</style>";
            for (String shown : List.of("class=n style='display:block'", "hidden style='display:block'", "hidden class=b")) {
                assertTrue(mail(css + "<p " + shown + ">KEPT</p>").contains("KEPT"), shown);
            }
            for (String hidden : List.of("class=i style='display:block'", "hidden", "hidden style='color:red'", "hidden=until-found class=b",
                    "hidden class=b style='display:none'")) {
                assertFalse(mail(css + "<p " + hidden + ">INJECTED</p>").contains("INJECTED"), hidden);
            }
        }

        @Test
        @DisplayName("class names and ids differ by case, but in quirks mode")
        void caseOfNames() {
            String html = "<style>.Note,#Main{display:none}</style><p class=note>ONE</p><p id=main>TWO</p><p class=Note>THREE</p>";
            String standards = converter.convertMail("<!DOCTYPE html>" + html, 0);
            assertTrue(standards.contains("ONE") && standards.contains("TWO"), standards);
            assertFalse(standards.contains("THREE"), standards);
            String quirks = mail(html);
            assertFalse(quirks.contains("ONE") || quirks.contains("TWO") || quirks.contains("THREE"), quirks);
        }

        @Test
        @DisplayName("text moved beside every page, or behind the end of its box, is hidden")
        void besideThePage() {
            for (String style : List.of("float:left;margin-left:-9999px", "text-indent:100%;white-space:nowrap;overflow:hidden",
                    "text-indent:110%;white-space:pre;overflow-x:hidden")) {
                assertFalse(mail("<div style='" + style + "'>INJECTED</div>").contains("INJECTED"), style);
                assertFalse(mail("<style>.h{" + style + "}</style><div class=h>INJECTED</div>").contains("INJECTED"), style);
            }
            for (String style : List.of("float:left;margin-left:-1200px", "float:right;margin-left:-9999px", "text-indent:100%;overflow:hidden",
                    "text-indent:100%;white-space:nowrap", "text-indent:50%;white-space:nowrap;overflow:hidden",
                    "display:inline;text-indent:100%;white-space:nowrap;overflow:hidden")) {
                assertTrue(mail("<div style='" + style + "'>KEPT</div>").contains("KEPT"), style);
            }
        }
    }

    @Nested
    @DisplayName("mail: a zero font size and a transparent colour from style rules")
    class TextFromRules {

        private String styled(String css, String body) {
            return mail("<style>" + css + "</style>" + body);
        }

        @ParameterizedTest
        @ValueSource(strings = {".h{font-size:0}", ".h{font-size:1px}", "p.h{font:0/0 a}", ".h{color:transparent}",
                ".h{color:rgba(0,0,0,0)!important}",
                ".h{-webkit-text-fill-color:transparent}", ".h{font-size:0}p{font-size:14px}", ".h{font-size:0!important}p#i{font-size:14px}",
                ".h{font-size:0}@layer{p#i{font-size:14px}}", "@supports not (color:red){p#i{font-size:14px}}.h{font-size:0}",
                ".h{font-size:0}@media (max-width:600px){.h{font-size:14px}}", "div{font-size:0}", "html{font-size:14px}body{color:transparent}",
                ".h{font-size:14px}.h{font-size:0}", ".h{color:transparent;background:url(a.png) text}", ".h{font-size:0;animation:none}",
                ".h{color:transparent}p{color:var(--c)}", "p:has(b){font-size:14px}.h{font-size:0}"})
        @DisplayName("hides the text")
        void hides(String css) {
            String out = styled(css, "<div><p class=h id=i>INJECTED</p></div>");
            assertFalse(out.contains("INJECTED"), css);
        }

        @ParameterizedTest
        @ValueSource(strings = {".h{font-size:0}.c{font-size:14px}", ".h{font-size:0}.c{font:14px Arial}", ".h{font-size:0}p{font-size:small}",
                ".h{color:transparent}.c{color:#333}", ".h{color:transparent}.c{-webkit-text-fill-color:red}",
                ".h{color:transparent}.c{color:initial}",
                ".h{-webkit-text-fill-color:transparent}.c{-webkit-text-fill-color:currentcolor}", ".h{font-size:0}#j{font-size:14px}.c{font-size:0}",
                ".h{font-size:0;font-size:14px}", "@layer{p.c{font-size:0}}.c{font-size:14px}",
                ".h{color:transparent;background:linear-gradient(red,blue);background-clip:text}", ".h:hover{font-size:0}",
                ".h + .c{color:transparent}"})
        @DisplayName("text that another rule shows is kept")
        void shows(String css) {
            String out = styled(css, "<div class=h><p class=c id=j>KEPT</p></div>");
            assertTrue(out.contains("KEPT"), css);
        }

        @Test
        @DisplayName("an inline style wins over a rule, unless the rule is important")
        void inline() {
            assertTrue(styled(".h{font-size:0}", "<p class=h style=\"font-size:14px\">KEPT</p>").contains("KEPT"));
            assertTrue(styled(".h{font-size:0}", "<div class=h><p style=\"font-size:14px\">KEPT</p></div>").contains("KEPT"));
            assertTrue(styled(".h{color:transparent}", "<p class=h style=\"color:#333\">KEPT</p>").contains("KEPT"));
            assertTrue(styled(".c{font-size:14px}", "<div style=\"font-size:0\"><p class=c>KEPT</p></div>").contains("KEPT"));
            assertTrue(styled("p{color:#333}", "<div style=\"color:transparent\"><p>KEPT</p></div>").contains("KEPT"));
            assertTrue(styled(".h{color:transparent}", "<p class=h style=\"background:linear-gradient(red,blue) text\">KEPT</p>").contains("KEPT"));
            assertTrue(styled(".h{font-size:0!important}", "<p class=h style=\"font-size:14px!important\">KEPT</p>").contains("KEPT"));
            assertTrue(styled(".h{color:transparent}", "<p class=h><a href=\"https://x.example\">KEPT</a></p>").contains("KEPT"));
            assertFalse(styled(".h{font-size:0!important}", "<p class=h style=\"font-size:14px\">GONE</p>").contains("GONE"));
            assertFalse(styled(".h{color:transparent}a{color:inherit}", "<p class=h><a href=\"https://x.example\">GONE</a></p>").contains("GONE"));
        }

        @Test
        @DisplayName("a rule's colour is not compared with a background the rules may set")
        void whiteOnDark() {
            assertTrue(styled(".hero{background:#000;color:#fff}.x{font-size:0}", "<p class=hero>KEPT</p>").contains("KEPT"));
        }
    }

    @Nested
    @DisplayName("mail: how a style block is written does not decide whether it is read")
    class Spelling {

        @ParameterizedTest
        @ValueSource(strings = {".z\\{{} .h{display:none}", ".z\\\"{} .h{display:none}", "[title='}{']{} .h{display:none}",
                "<!-- .h{display:none} -->",
                "@media \\{ {} .h{display:none}", ".h{display:none", ".a,.b\\,c,.h{display:none}", ".h{font-size:%1$spx}", ".h{opacity:0.%1$s}",
                ".h{transform:%2$s scale(0)}", ".h{clip-path:inset(%1$s50%%)}", ".x{display:block}.h{display:block}.y{margin-top:-9999px}"})
        @DisplayName("the rule hides its element")
        void read(String css) {
            String zeros = "0".repeat(2000);
            String rule = css.contains("%1$s") || css.contains("%2$s") ? css.formatted(zeros, "translate(0) ".repeat(2000)) : css;
            String out = mail("<style>" + rule + "</style><span class=\"x y h\">INJECTED</span>");
            assertFalse(out.contains("INJECTED"), css);
        }

        @Test
        @DisplayName("a long value is read inline, in a time that grows with its length")
        void longValues() {
            for (String style : new String[]{"font-size:" + "0".repeat(300_000) + "px", "transform:" + "translate(0) ".repeat(40_000) + "scale(0)",
                    "text-indent:-9999px;background:" + "url(x) ".repeat(60_000), "filter:" + "blur(0)".repeat(60_000) + "opacity(0)"}) {
                String out = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> mail("<div style=\"" + style + "\">INJECTED</div>"));
                assertFalse(out.contains("INJECTED"), style.substring(0, 30));
            }
        }

        @Test
        @DisplayName("a length without a unit does not undo one that hides")
        void unitless() {
            for (String style : new String[]{"text-indent:-9999px;text-indent:5", "margin-left:-9999px;margin:5",
                    "margin-left:-9999px;padding-left:9999",
                    "position:absolute;left:-9999px;left:10", "text-indent:-9999", "text-indent:-9999px;text-indent:auto"}) {
                assertFalse(mail("<div style=\"" + style + "\">INJECTED</div>").contains("INJECTED"), style);
            }
            assertTrue(mail("<div style=\"margin-left:-9999px;margin-left:0\">KEPT</div>").contains("KEPT"));
        }

        @Test
        @DisplayName("a:link matches every link")
        void link() {
            String out = mail("<style>a:link{display:none}</style><a href=\"https://x.example\">GONE</a><a name=x>KEPT</a>");
            assertFalse(out.contains("GONE"), out);
            assertTrue(out.contains("KEPT"), out);
        }
    }

    @Nested
    @DisplayName("pages: script-revealed content survives")
    class PageMode {

        @Test
        @DisplayName("an accordion hidden by display:none and a class rule")
        void accordion() {
            String html = "<style>.faq-answer{display:none}.open .faq-answer{display:block}</style>"
                    + "<div class=\"faq\"><h3>How do I reset my password?</h3><div class=\"faq-answer\" style=\"display:none\">"
                    + "ACCORDION-ANSWER</div></div>";

            assertTrue(page(html).contains("ACCORDION-ANSWER"), page(html));
        }

        @Test
        @DisplayName("a tab panel with the hidden attribute")
        void hiddenTabPanel() {
            String html = "<div role=\"tabpanel\" id=\"tab-2\" hidden><p>TAB-PANEL-TWO</p></div>";

            assertTrue(page(html).contains("TAB-PANEL-TWO"), page(html));
        }

        @Test
        @DisplayName("a fade-in-on-scroll block starting at opacity:0")
        void fadeIn() {
            String html = "<section class=\"reveal\" style=\"opacity:0;transform:translateY(20px)\"><p>FADE-IN-CONTENT</p></section>";

            assertTrue(page(html).contains("FADE-IN-CONTENT"), page(html));
        }

        @Test
        @DisplayName("screen-reader-only text, inline or by class")
        void srOnly() {
            String html = "<style>.sr-only{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0,0,0,0)}</style>"
                    + "<span class=\"sr-only\">SR-ONLY-CLASS</span>"
                    + "<span style=\"position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0)\">SR-ONLY-INLINE</span>"
                    + "<a href=\"#main\" style=\"position:absolute;left:-10000px\">SKIP-LINK-TEXT</a>"
                    + "<div style=\"visibility:hidden\">TOGGLED-VISIBILITY</div>";

            String out = page(html);
            assertTrue(out.contains("SR-ONLY-CLASS"), out);
            assertTrue(out.contains("SR-ONLY-INLINE"), out);
            assertTrue(out.contains("TOGGLED-VISIBILITY"), out);
            assertTrue(out.contains("SKIP-LINK-TEXT"), out);
        }

        @Test
        @DisplayName("white text with no stated background is kept: a page's background comes from its stylesheet")
        void whiteOnUnknown() {
            assertTrue(page("<p style=\"color:#ffffff\">WHITE</p>").contains("WHITE"));
            assertFalse(mail("<p style=\"color:#ffffff\">WHITE</p>").contains("WHITE"), "mail clients render on white");
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "<!-- INJECTED -->",
                "<p style=\"font-size:0\">INJECTED</p>",
                "<p style=\"font-size:0px\">INJECTED</p>",
                "<p style=\"font-size:1px\">INJECTED</p>",
                "<p style=\"font-size:0.5pt\">INJECTED</p>",
                "<div style=\"font-size:0\"><span>INJECTED</span></div>",
                "<p style=\"color:transparent\">INJECTED</p>",
                "<p style=\"color:rgba(0,0,0,0)\">INJECTED</p>",
                "<div style=\"background-color:#336699\"><span style=\"color:#336699\">INJECTED</span></div>",
                "<div style=\"background:#123456 url(x.png) no-repeat\"><span style=\"color:#123457\">INJECTED</span></div>",
                "<table bgcolor=\"black\"><tr><td><font color=\"#000\">INJECTED</font></td></tr></table>",
                "<div style=\"background:midnightblue\"><p style=\"color:#191970\">INJECTED</p></div>",
                "<div style=\"background:hsl(210, 50%, 40%)\"><p style=\"color:#336699\">INJECTED</p></div>",
                "<div style=\"background:#fff\"><p style=\"color:hsl(0 0% 100%)\">INJECTED</p></div>",
                "<div style=\"background:#fff\"><p style=\"color:ghostwhite\">INJECTED</p></div>",
                "<div style=\"background:rgb(10, 20, 30)\"><p style=\"color:rgb(12,20,30)\">INJECTED</p></div>",
                "<p style=\"-webkit-text-fill-color:transparent\">INJECTED</p>",
                "<p style=\"color:#336699;-webkit-text-fill-color:rgba(0,0,0,0)\">INJECTED</p>",
                "<div style=\"-webkit-text-fill-color:transparent\"><span style=\"color:red\">INJECTED</span></div>",
                "<div style=\"background:#fff\"><p style=\"color:#000;-webkit-text-fill-color:#fff\">INJECTED</p></div>",
                "<p style=\"-webkit-text-fill-color:transparent;-webkit-text-fill-color:bogus\">INJECTED</p>",
                "<p style=\"background-clip:text;color:transparent\">INJECTED</p>",
                "<p style=\"background-image:linear-gradient(,red);background-clip:text;color:transparent\">INJECTED</p>",
                "<p style=\"background-image:linear-gradient();background-clip:text;color:transparent\">INJECTED</p>",
                "<p style=\"background:linear-gradient(red,) text;color:transparent\">INJECTED</p>",
                "<p style=\"color:transparent;background:red!important;background-image:linear-gradient(blue,blue);background-clip:text\">"
                        + "INJECTED</p>",
                "<p style=\"background:linear-gradient(red,blue);color:transparent\">INJECTED</p>",
                "<p style=\"background:linear-gradient(foo,bar) text;color:transparent\">INJECTED</p>",
                "<p style=\"background:linear-gradient(currentcolor,currentcolor) text;color:transparent\">INJECTED</p>",
                "<p style=\"background:linear-gradient(red,blue) text;background-size:0 0;color:transparent\">INJECTED</p>",
                "<p style=\"font:0/0 a\">INJECTED</p>",
                "<p style=\"font-size:0;font:16px\">INJECTED</p>",
                "<p style=\"font-size:0;font:16px/x Arial\">INJECTED</p>",
                "<p style=\"font-size:0;font-size:16\">INJECTED</p>",
                "<div style=\"background:#fff\"><p style=\"background:linear-gradient(#fff,#fff);background-clip:text;color:transparent\">INJECTED</p></div>",
                "<p style=\"background-image:linear-gradient(transparent, rgba(0,0,0,0));background-clip:text;color:transparent\">INJECTED</p>",
                "<p style=\"background-image:linear-gradient(red,blue);background-clip:text;background:none;color:transparent\">INJECTED</p>"})
        @DisplayName("comments, 1px text, transparent text and explicitly same-coloured text still go — in both modes")
        void stillRemoved(String html) {
            assertFalse(page(html).contains("INJECTED"), page(html));
            assertFalse(mail(html).contains("INJECTED"), mail(html));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "<div style=\"font-size:0\"><span style=\"font-size:14px\">KEPT</span></div>",
                "<div style=\"background:#000\"><span style=\"color:#fff\">KEPT</span></div>",
                "<p style=\"font-size:0.8em\">KEPT</p>",
                "<p style=\"color:#336699\">KEPT</p>",
                "<p style=\"color:transparent;-webkit-text-fill-color:#336699\">KEPT</p>",
                "<div style=\"-webkit-text-fill-color:transparent\"><span style=\"-webkit-text-fill-color:currentcolor\">KEPT</span></div>",
                "<div style=\"background:#fff\"><p style=\"color:#fff;-webkit-text-fill-color:#000\">KEPT</p></div>",
                "<h1 style=\"background:linear-gradient(90deg, #f00, rgb(0, 0, 255) 80%);-webkit-background-clip:text;"
                        + "-webkit-text-fill-color:transparent\">KEPT</h1>",
                "<h1 style=\"background-image:linear-gradient(to right, red, blue);background-clip:text;color:transparent\"><b>KEPT</b></h1>",
                "<h1 style=\"background:linear-gradient(red, blue) text;color:transparent\">KEPT</h1>",
                "<h1 style=\"background-image:linear-gradient(red,blue);background-image:linear-gradient(,red);background-clip:text;"
                        + "color:transparent\">KEPT</h1>",
                "<h1 style=\"background-image:url(a.png),linear-gradient(red,rgb(0,0,205));background-clip:text;"
                        + "color:transparent\">KEPT</h1>",
                "<h1 style=\"color:transparent;background:red!important;background-image:linear-gradient(red,blue)!important;"
                        + "background-clip:text!important\">KEPT</h1>",
                "<h1 style=\"background:-webkit-gradient(linear,left top,right top,from(red),to(blue)) text;color:transparent\">KEPT</h1>",
                "<h1 style=\"background-image:linear-gradient(lab(50% 20 30),red 0%);background-clip:text;color:transparent\">KEPT</h1>",
                "<div style=\"font-size:0\"><font size=3>KEPT</font></div>",
                "<div style=\"font-size:0\"><p style=\"font:italic 700 14px/1.5 Arial, sans-serif\">KEPT</p></div>",
                "<div style=\"font-size:0;font:14px 'A B'\">KEPT</div>"})
        @DisplayName("an override or a contrasting colour keeps the text, in both modes")
        void kept(String html) {
            assertTrue(page(html).contains("KEPT"), page(html));
            assertTrue(mail(html).contains("KEPT"), mail(html));
        }

        @Test
        @DisplayName("text an image shows through is kept on a page; a mail's images are usually not loaded")
        void imageInTheShapeOfTheText() {
            for (String background : new String[]{"background:url(foil.png) text",
                    "background-image:image-set(url(a.png) 1x);background-clip:text"}) {
                String html = "<h1 style=\"" + background + ";color:transparent\">FOIL</h1>";
                assertTrue(page(html).contains("FOIL"), page(html));
                assertFalse(mail(html).contains("FOIL"), mail(html));
            }
        }
    }

    @Test
    @DisplayName("mail: black-on-black from a bgcolor counts the default text colour")
    void defaultTextOnBlack() {
        assertFalse(mail("<table bgcolor=\"#000000\"><tr><td>DARK</td></tr></table>").contains("DARK"));
        assertTrue(mail("<table bgcolor=\"#000000\"><tr><td style=\"color:#eee\">LIGHT</td></tr></table>").contains("LIGHT"));
        assertTrue(page("<table bgcolor=\"#000000\"><tr><td>DARK</td></tr></table>").contains("DARK"), "no assumed text colour on pages");
    }

    @Test
    @DisplayName("hex colours: short, long and alpha forms parse to the same channels")
    void hexColours() {
        assertEquals(new HiddenContentFilter.Rgb(0x1a, 0x2b, 0x3c), HiddenContentFilter.colour("#1A2B3C"));
        assertEquals(new HiddenContentFilter.Rgb(0xaa, 0xbb, 0xcc), HiddenContentFilter.colour("#abc"));
        assertEquals(new HiddenContentFilter.Rgb(0xaa, 0xbb, 0xcc), HiddenContentFilter.colour("#abcf"));
        assertEquals(new HiddenContentFilter.Rgb(0xff, 0x00, 0x80), HiddenContentFilter.colour("#ff008000"));
        assertNull(HiddenContentFilter.colour("#abcde"));
        assertEquals(new HiddenContentFilter.Rgb(255, 0, 0), HiddenContentFilter.colour("hsl(0, 100%, 50%)"));
        assertEquals(new HiddenContentFilter.Rgb(0, 128, 0), HiddenContentFilter.colour("hsl(120deg 100% 25%)"));
        assertEquals(new HiddenContentFilter.Rgb(0, 0, 255), HiddenContentFilter.colour("hsl(-0.333333turn 100% 50%)"));
        assertEquals(new HiddenContentFilter.Rgb(102, 51, 153), HiddenContentFilter.colour("RebeccaPurple"));
        assertFalse(mail("<p style=\"color:#00000000\">ALPHA8</p>").contains("ALPHA8"), "8-digit hex with zero alpha is transparent");
        assertFalse(mail("<p style=\"color:#0000\">ALPHA4</p>").contains("ALPHA4"), "4-digit hex with zero alpha is transparent");
        assertTrue(mail("<p style=\"color:#000000ff\">OPAQUE</p>").contains("OPAQUE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2ex", "3ch", "1vw", "2cm", "1in"})
    @DisplayName("a font size in a unit with no conversion, and no inherited size, keeps the text")
    void unconvertedFontUnit(String size) {
        String html = "<p style=\"font-size:" + size + "\">SIZED</p>";
        assertTrue(mail(html).contains("SIZED"));
        assertTrue(page(html).contains("SIZED"));
    }

    @Test
    @DisplayName("the count reports what was removed, and a deep document does not overflow the stack")
    void countAndDepth() {
        var doc = Jsoup.parse("<div style=\"display:none\">a</div><!-- b --><p style=\"font-size:0\">c</p>");
        assertEquals(3, HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.MAIL));
        var page = Jsoup.parse("<div style=\"display:none\">a</div><!-- b --><p style=\"font-size:0\">c</p>");
        assertEquals(2, HiddenContentFilter.removeHidden(page, HiddenContentFilter.Mode.PAGE));

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            deep.append("<div style=\"color:#111\">");
        }
        deep.append("text");
        HiddenContentFilter.removeHidden(Jsoup.parse(deep.toString()), HiddenContentFilter.Mode.MAIL);
    }

    @Nested
    @DisplayName("hostile style blocks are read in linear time, and never only in part")
    class HostileStylesheets {

        private static final Duration BUDGET = Duration.ofSeconds(10);

        private void assertStillApplied(String junk) {
            String html = "<style>" + junk + "</style><style>.late{display:none}</style><p>VISIBLE</p><p class=\"late\">INJECTED</p>";
            String out = assertTimeoutPreemptively(BUDGET, () -> converter.convertMail(html, 0));
            assertTrue(out.contains("VISIBLE"), out);
            assertFalse(out.contains("INJECTED"), "a rule after the junk must still be read");
        }

        @Test
        @DisplayName("'/* ' repeated over 3 MB, never closed")
        void repeatedCommentOpeners() {
            // With a space between them no two openers form a "*/", so a lazy
            // /\*.*?\*/ regex scans to the end from every one of them.
            assertStillApplied("/* ".repeat(1_000_000));
            assertStillApplied("/*".repeat(1_000_000));
        }

        @Test
        @DisplayName("one unterminated '/*' and 4 MB of body")
        void unterminatedComment() {
            assertStillApplied("/*" + "x".repeat(4_000_000));
        }

        @Test
        @DisplayName("a 4 MB brace-less block")
        void braceless() {
            assertStillApplied("a b c ".repeat(700_000));
        }

        @Test
        @DisplayName("2 MB of at-statements and of unclosed at-blocks")
        void atRules() {
            assertStillApplied("@a;".repeat(700_000));
            assertStillApplied("@media x {".repeat(200_000));
        }

        @Test
        @DisplayName("2 MB of nested at-blocks that are entered, closed and unclosed")
        void enteredAtBlocks() {
            // Entered blocks are read in place rather than recursed into, so depth
            // costs neither stack nor a second pass over the text.
            assertStillApplied("@media screen {".repeat(140_000));
            assertStillApplied("@layer{@supports (x){".repeat(100_000) + "}}".repeat(100_000));
            assertStillApplied("@supports (gap:x){@media screen{.r{color:inherit}".repeat(60_000));
        }

        @ParameterizedTest
        @ValueSource(strings = {"0 ", "0,", "(", "linear-gradient(", "linear-gradient(red,blue),", "url(x.png) ", "center/0 ", "text,"})
        @DisplayName("3 MB of a background in a block whose condition is not known")
        void longBackground(String part) {
            String many = part.repeat(100_000 / part.length());
            for (String property : List.of("background", "background-image", "background-size", "background-position", "background-repeat",
                    "background-clip", "background-color")) {
                String junk = ("@supports (gap:x){p{" + property + ":" + many + "}}").repeat(30);
                if (part.endsWith(",") && (property.equals("background") || property.equals("background-image"))) {
                    // More layers than are read: the text may have any background.
                    String out = assertTimeoutPreemptively(BUDGET,
                            () -> converter.convertMail("<style>" + junk + "</style><p>TEXT</p><b>MORE</b>", 0));
                    assertFalse(out.contains("TEXT"), property);
                    assertTrue(out.contains("MORE"), property);
                    continue;
                }
                assertStillApplied(junk);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"(", "((", "not (", "(display:block) and ", "(display:block) or ", "(gap:x) or ", "selector(", "selector(a) and ",
                "(selector(a.b > c)) and ", "/*", "/**/", "(/**/", "\"", "\\", "url(", ")", "a ", "a > ", ":has(a", "-webkit-", "0", " "})
        @DisplayName("3 MB of a condition")
        void longCondition(String part) {
            String many = part.repeat(3_000_000 / part.length());
            assertStillApplied("@supports " + many + "{.r{color:red}} ".repeat(3));
            assertStillApplied("@supports selector(" + many + ") {.r{color:red}}");
            assertStillApplied("@supports (" + many + "(display:block)" + ")".repeat(1_000_000) + "{.r{color:red}}");
        }

        @Test
        @DisplayName("a 5 MB block of opening braces")
        void openBraces() {
            assertStillApplied("a{".repeat(2_500_000));
        }

        @Test
        @DisplayName("a rule after 3 MB of ordinary rules is still applied (no rule cap)")
        void ruleAfterManyRules() {
            assertStillApplied(".r{color:red}".repeat(250_000));
        }

        @Test
        @DisplayName("thousands of hiding rules for one element: hidden, in bounded work per element")
        void manyCandidates() {
            StringBuilder css = new StringBuilder();
            for (int i = 0; i < 100_000; i++) {
                css.append(".a.b").append(i).append("{display:none}");
            }
            String html = "<style>" + css + "</style><p>VISIBLE</p>" + "<p class=\"a\">MANY</p>".repeat(2000);
            String out = assertTimeoutPreemptively(BUDGET, () -> converter.convertMail(html, 0));
            assertTrue(out.contains("VISIBLE"));
            assertFalse(out.contains("MANY"), "an element hundreds of rules could hide counts as hidden");
        }
    }

    @Test
    @DisplayName("the selector reader: escapes, states, pseudo-elements and what it cannot judge")
    void selectorReader() {
        var selector = CssSelector.readList("body > div.Outer  td#Cell.x.y:nth-child(2)[data-q]", true).getFirst();
        assertEquals("td", selector.subject().tag());
        assertEquals("cell", selector.subject().id());
        assertEquals(Set.of("x", "y"), selector.subject().classes());
        assertEquals(2, selector.subject().conditions().size());
        assertEquals(3, selector.parts().size());
        assertEquals(1 << 20 | 5 << 10 | 3, selector.specificity());
        assertEquals(CssSelector.Verdict.NEVER, CssSelector.readList("a:hover", true).getFirst().verdict());
        assertFalse(CssSelector.readList("p::after", true).getFirst().isUsable());
        assertFalse(CssSelector.readList("p:has(b)", true).getFirst().isUsable());
        assertFalse(CssSelector.readList("p >", true).getFirst().isUsable());
        assertEquals(Set.of("abc"), CssSelector.readList(".\\61 bc", true).getFirst().subject().classes());
        assertEquals(2, HiddenStylesheetRules.splitTopLevel(".a, :is(.b, .c)").size());
        assertEquals(2, HiddenStylesheetRules.splitTopLevel("[a=\",\"], .b\\,c").size());
    }

    @Nested
    @DisplayName("mail: a hiding rule that names no tag, id or class does not empty the mail")
    class ReducedSelectors {

        private String styled(String rule, String body) {
            return mail("<style>" + rule + "</style>" + body);
        }

        @ParameterizedTest
        @ValueSource(strings = {"[hidden]{display:none}", "*[hidden]{display:none}", "[lang=x-hidden]{display:none}",
                "[data-x]{display:none}", ":empty{display:none}", "div:empty{display:none}", "p:empty{display:none}"})
        void bodySurvives(String rule) {
            String out = styled(rule, "<div><p>VISIBLE</p><p></p></div>");
            assertTrue(out.contains("VISIBLE"), rule + " emptied the mail: " + out);
        }

        @Test
        @DisplayName("an attribute rule hides exactly the elements with that attribute")
        void attributeRule() {
            String out = styled("[data-x]{display:none}", "<p>KEPT</p><p data-x=\"1\">GONE</p>");
            assertTrue(out.contains("KEPT"));
            assertFalse(out.contains("GONE"));
        }

        @Test
        @DisplayName("structural pseudo-classes hide exactly the matching positions")
        void structuralRules() {
            String list = "<ul><li>ONE</li><li>TWO</li><li>THREE</li><li>FOUR</li></ul>";
            String first = styled("li:first-child{display:none}", list);
            assertFalse(first.contains("ONE"));
            assertTrue(first.contains("TWO") && first.contains("FOUR"));
            String last = styled("li:last-child{display:none}", list);
            assertFalse(last.contains("FOUR"));
            assertTrue(last.contains("ONE"));
            String even = styled("li:nth-child(even){display:none}", list);
            assertTrue(even.contains("ONE") && even.contains("THREE"));
            assertFalse(even.contains("TWO") || even.contains("FOUR"));
            String fromEnd = styled("li:nth-last-child(-n+2){display:none}", list);
            assertTrue(fromEnd.contains("ONE") && fromEnd.contains("TWO"));
            assertFalse(fromEnd.contains("THREE") || fromEnd.contains("FOUR"));
            String only = styled("span:only-child{display:none}", "<p><span>ALONE</span></p><p><span>A</span><span>B</span></p>");
            assertFalse(only.contains("ALONE"));
            assertTrue(only.contains("A") && only.contains("B"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"p:nth-of-type(2)", "p + p", "section > p ~ p", "p:not(:first-child)", "p:last-of-type", ":is(.x, p):nth-child(n+2)",
                "section p:not(.a):not(:hover)", ":where([data-n=\"2\"])", "[data-n=2i]:foo, [data-n='2' i]", "p:nth-of-type(+2)",
                "p[data-n^='2'][data-n$='2']",
                "html:root section > *:nth-last-child(1)", "body:not(p) .b", "p.b:defined:read-only:lang(en)", "\\70.b", "p.b:not(:is(a, .c))"})
        @DisplayName("a rule hides the elements its selector matches, and no others")
        void exactly(String selector) {
            String out = styled(selector + "{display:none}",
                    "<section lang=en-GB><p class=a data-n=1>FIRST</p><p class=b data-n=2>SECOND</p></section>");
            assertTrue(out.contains("FIRST"), out);
            assertFalse(out.contains("SECOND"), out);
        }

        @ParameterizedTest
        @ValueSource(strings = {"p:nth-of-type(99999)", ":is(.x)", ":not(p, section, body, html, div)", "section > div p", "p:has(b)", "p:foo",
                "p:not(:foo)",
                "p:not(:is(.x, :foo))", "p:hover", "p:is(:hover, .x)", "p:nth-child(2 of .x)", "p:nth-child(x)", "p::first-line", "p:first-line",
                "p[1a]",
                "p[data-n=2]", "p[class=x]", "p[class~='']", "p:empty", "div p + p", ".1", "p..a", "p >", "p || p", "svg|p", "p:lang(de)",
                "p:dir(rtl)", "p#x"})
        @DisplayName("a rule whose selector matches nothing, or that cannot be judged, hides nothing")
        void keepsText(String selector) {
            String out = styled(selector + "{display:none}",
                    "<section lang=en><p class=a data-n=1>FIRST</p><p class=b data-n=2>SECOND</p></section>");
            assertTrue(out.contains("FIRST") && out.contains("SECOND"), out);
        }

        @ParameterizedTest
        @CsvSource({"[data-kind=\"Promo\"],false", "[data-kind=Promo],false", "[data-kind=\"Promo\" i],true", "[data-kind=PROMO I],true",
                "[data-kind=promo],true", "[data-kind=\"\\50romo\"],false", "[data-kind=\"\\70romo\"],true", "[data-kind^=PRO],false",
                "[data-kind^=PRO i],true", "[title*=ELLO],false", "[|title^=Hello],true", "[|title=a],false", "[ |data-kind=promo],true",
                "[|class~=X],true", "[|class~=h],false", "[*|class~=X],true", "[||class],false", "*|p.X,true", "*|*.X,true", "*|,false", "|p,false",
                "[class=x],false", "[id=y],false",
                "[type=text],true", "[type=\"text\" s],false", "[type=\"Text\" s],true", "[align=CENTER],true", "[lang|=DE],true", "[dir=RTL],true",
                "[title~=\"Hello you\"],false", "[title~=Hello],true", "[title=\"\u212Aelvin\" i],false"})
        @DisplayName("an attribute's value counts as written, but for the i flag and the attributes HTML compares without case")
        void caseOfAttributeValues(String selector, boolean hides) {
            String element = "<p data-kind=promo title='Hello you there' class=X id=Y type=Text align=center lang=de-AT dir=rtl>TEXT</p>"
                    + "<p title=kelvin>OTHER</p>";
            for (String doctype : List.of("<!DOCTYPE html>", "")) {
                String out = converter.convertMail(doctype + "<style>" + selector + "{display:none}</style>" + element, 0);
                assertEquals(!hides, out.contains("TEXT"), selector);
                assertTrue(out.contains("OTHER"), selector);
            }
        }

        @Test
        @DisplayName("positions stay linear on a very wide parent")
        void wideParent() {
            StringBuilder wide = new StringBuilder("<div>");
            for (int i = 0; i < 100_000; i++) {
                wide.append("<span>s</span>");
            }
            wide.append("<span>LAST</span></div>");
            String html = "<style>span:nth-child(3n+1){display:none} span:last-child{display:none}</style>" + wide;
            String out = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> mail(html));
            assertFalse(out.contains("LAST"));
        }
    }

    @Nested
    @DisplayName("mail: the work per element is bounded")
    class BoundedMatching {

        @Test
        @DisplayName("a selector may be long, repeat itself and nest: it is read as written")
        void longSelectors() {
            StringBuilder positions = new StringBuilder("p" + ":nth-child(n+1)".repeat(5000));
            for (int i = 0; i < 500; i++) {
                positions.append(":nth-child(n-").append(i).append(')');
            }
            assertEquals(502, CssSelector.readList(positions + ":first-child", true).getFirst().subject().conditions().size());
            String nested = ":is(".repeat(20) + ".g" + ")".repeat(20);
            for (String selector : new String[]{positions + ":first-child", nested, "* ".repeat(3) + ".g", "body " + "* > ".repeat(1) + ".g"}) {
                String out = converter.convertMail("<style>" + selector + "{display:none}</style><div><p class=g>GONE</p><p>KEPT</p></div>", 0);
                assertFalse(out.contains("GONE"), out);
                assertTrue(out.contains("KEPT"), out);
            }
            String deep = ":not(".repeat(200_000) + ".g";
            assertTrue(converter.convertMail("<style>" + deep + "{display:none}</style><p>KEPT</p>", 0).contains("KEPT"));
        }

        @Test
        @DisplayName("a document that takes too much work is refused, not passed on with its hidden text")
        void exceedingTheWorkIsRefused() {
            String html = "<style>.a{display:none}</style><p class=\"a\">HIDDEN</p>" + "<b>x</b>".repeat(1000);
            assertThrows(HiddenContentUndecidedException.class, () -> converter.convertMail(Jsoup.parse(html), 0, new HtmlWork(500)));

            assertFalse(converter.convertMail(Jsoup.parse(html), 0, new HtmlWork(5000)).contains("HIDDEN"));
        }

        @Test
        @DisplayName("what is long to compare costs more: attribute values, ids, comments")
        void longComparisonsCostMore() {
            String rules = "<style>" + "[title*=zz]{color:red}*:not(#q){color:red}p:empty{color:red}".repeat(100) + "p{font-size:0}</style>";
            long plain = spent(rules + "<p title=a id=a>x</p>");
            String background = "<style>p{background-image:" + "url(a),".repeat(60) + "none}span{display:none}</style>";
            assertTrue(spent(background + "<p>x</p>".repeat(100)) > 2 * spent(background.replace("url(a),", "") + "<p>x</p>".repeat(100)));
            for (String element : List.of("<p title='" + "a".repeat(100_000) + "'>x</p>", "<p id='" + "a".repeat(100_000) + "'>x</p>")) {
                assertTrue(spent(rules + element) > 100 * plain, element.substring(0, 10));
            }
        }

        @Test
        @DisplayName("layers and long values are paid for by each element they are read for")
        void perElementWork() {
            StringBuilder layers = new StringBuilder("<style>.z{color:transparent}");
            for (int i = 0; i < 400; i++) {
                layers.append("@layer l").append(i).append("{.a{font-size:14px;color:red}}");
            }
            String backgrounds = "<style>.z{color:transparent}.a{background:" + "url(a) 0 0/2px 2px no-repeat,".repeat(30) + "none}</style>";
            for (String html : List.of(layers + "</style>" + "<p class=a>x</p>".repeat(400),
                    backgrounds + "<p class=a>x</p>".repeat(400))) {
                assertThrows(HiddenContentUndecidedException.class, () -> converter.convertMail(Jsoup.parse(html), 0, new HtmlWork(900_000)),
                        html.substring(0, 40));
            }
        }

        @Test
        @DisplayName("of the last frame of an animation only properties browsers know are kept")
        void lastFrameIsSmall() {
            StringBuilder frame = new StringBuilder("<style>@keyframes f{to{opacity:1;");
            for (int i = 0; i < 1000; i++) {
                frame.append("made-up").append(i).append(":1;");
            }
            var sheet = HiddenStylesheetRules.read(Jsoup.parse(frame + "}}</style>"));
            assertEquals(Map.of("f", Map.of("opacity", "1")), sheet.keyframes(false).lastFrames());
        }

        /**
         * Conditions with a long operand, each looked at for every paragraph: the
         * selector, and the start tag of the one element around them.
         */
        static Stream<Arguments> longOperands() {
            String half = "a".repeat(5_000);
            String title = "<div title='" + "a".repeat(20_000) + "'>";
            String names = IntStream.range(0, 5_000).mapToObj(i -> "c" + i).collect(Collectors.joining(" "));
            String many = IntStream.range(0, 400).mapToObj(i -> "x" + i).collect(Collectors.joining(" "));
            return Stream.of(arguments("div[title*='" + half + "b" + half + "']", title),
                    arguments("div[title~='" + half + "b" + half + "']", title),
                    arguments("div[title~='" + half + " " + half + "']", title),
                    arguments("div[title^='" + half + half + "b']", title),
                    arguments("div[title$='b" + half + half + "']", title),
                    arguments("div[title='" + half + half + half + "aaaab" + half.substring(5) + "']", title),
                    arguments("div[title|='" + half + half + half + half + "b']", title),
                    arguments("div[lang|='" + half + half + half + half + "b']", "<div lang=a>"),
                    arguments("div:lang(" + half + half + half + half + "b)", "<div lang=a>"),
                    arguments("div:lang(" + half + half + "b)", "<div lang='" + half + half + "'>"),
                    arguments("div." + names.replace(" ", ".") + ".last", "<div class='" + names + "'>"),
                    arguments("div#" + half + half + "b", "<div id='" + half + half + "c'>"),
                    arguments("div[" + half + "b]", "<div " + many + " " + half + "c>"),
                    arguments(half + half + "b", "<" + half + half + "c>"));
        }

        @ParameterizedTest
        @MethodSource("longOperands")
        @DisplayName("a condition that is slow to compare is paid for by its length, for every element it is asked for")
        void longOperandsAreQuick(String condition, String around) {
            String html = "<style>" + condition + " p{display:none}</style>" + around + "<p>TEXT</p>".repeat(20_000);
            var doc = Jsoup.parse(html);
            var work = new HtmlWork();
            // Compared as they are written, the slowest of these take minutes.
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                try {
                    HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.MAIL, work);
                    assertTrue(doc.text().contains("TEXT"));
                } catch (HiddenContentUndecidedException e) {
                    assertTrue(work.left() < 0);
                }
            });
        }

        @ParameterizedTest
        @ValueSource(strings = {"=", "|=", "~=", "^=", "$=", "*="})
        @DisplayName("what an attribute condition takes grows with the attribute, not with the product of both")
        void attributeWork(String operator) {
            List<Long> spent = new ArrayList<>();
            for (int length : List.of(8_000, 16_000)) {
                spent.add(spent(
                        "<style>div[title" + operator + "'" + "a".repeat(length / 4) + "b" + "a".repeat(length / 4) + "'] p{display:none}</style>"
                                + "<div title='" + "a".repeat(length) + "'>" + "<p>x</p>".repeat(100),
                        HiddenContentFilter.Mode.MAIL));
            }
            assertTrue(spent.get(0) > 100 * 8_000 / 16, spent.toString());
            assertEquals(2, spent.get(1) / (double) spent.get(0), 0.1);
        }

        @Test
        @DisplayName("names and conditions with the same hash code are read as quickly as others")
        void sameHashes() {
            // "Aa" and "BB" have the same one, and so have all words made of them.
            List<String> words = IntStream.range(0, 1 << 15).mapToObj(i -> IntStream.range(0, 15)
                    .mapToObj(bit -> (i >> bit & 1) == 0 ? "Aa" : "BB").collect(Collectors.joining())).toList();
            for (String css : List.of("." + String.join(".", words), "[" + String.join("][", words) + "]")) {
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> CssSelector.readList(css, false), css.substring(0, 40));
            }
        }

        @Test
        @DisplayName("values a block may set are paid for by their length each time they are compared")
        void comparedValues() {
            StringBuilder css = new StringBuilder("<style>");
            for (int i = 0; i < 60; i++) {
                css.append("@supports (gap:x").append(i).append("){p{color:rgb(").append("0".repeat(5_000)).append(i + 100).append(",0,0)}}");
            }
            String last = "@supports (gap:y){" + "p,".repeat(2_000) + "p{color:rgb(" + "0".repeat(5_000) + "159,0,0)}}</style><p>x</p>";
            assertTrue(spent(css + last, HiddenContentFilter.Mode.MAIL) > 2_000L * 60 * 5_000 / 32);
        }

        @ParameterizedTest
        @CsvSource({"aabaabaaab,aabaaab,true", "aabaabaaab,aabaaaab,false", "abcabcabd,abcabd,true", "abab,ababa,false", "xab,ab,true", "a,b,false",
                "aaaa,aa,true"})
        @DisplayName("a part of an attribute is found wherever it starts")
        void partOfAttribute(String title, String part, boolean found) {
            assertEquals(!found, mail("<style>[title*='" + part + "']{display:none}</style><p title='" + title + "'>TEXT</p>").contains("TEXT"));
        }

        /** What {@code html} takes in one mode. */
        private long spent(String html, HiddenContentFilter.Mode mode) {
            var work = new HtmlWork();
            HiddenContentFilter.removeHidden(Jsoup.parse(html), mode, work);
            return HtmlWork.MAX_STEPS - work.left();
        }

        @Test
        @DisplayName("putting variables into colour functions has a limit for the whole document")
        void manyVariables() {
            StringBuilder css = new StringBuilder("<style>");
            for (int i = 0; i < 16; i++) {
                css.append("p{--a:").append(i).append(";--b:var(--a);--c:var(--b) var(--b)}");
            }
            css.append("p{background:linear-gradient(red");
            for (int i = 0; i < 20_000; i++) {
                css.append(",rgb(var(--c) ").append(i).append(")");
            }
            String html = css + ")}</style>" + "<p>TEXT</p>".repeat(20);
            assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(10), () -> mail(html)).contains("TEXT"));
        }

        @ParameterizedTest
        @EnumSource(HiddenContentFilter.Mode.class)
        @DisplayName("the layers and stops of a background are paid for, and cost twice as much when there are twice as many")
        void backgroundWork(HiddenContentFilter.Mode mode) {
            String layers = "<p style='color:#123;background:" + "url(a) 0 0/9px,".repeat(50) + "#fff'>x</p>";
            String stops = "<p style='color:#123;background:linear-gradient(red";
            for (String element : List.of(layers, stops + ",red".repeat(200) + ")'>x</p>")) {
                long some = spent(element.repeat(50), mode);
                assertTrue(some > 50 * 200 * 10, "paid " + some);
                assertEquals(2, spent(element.repeat(100), mode) / (double) some, 0.1);
            }
            long some = spent(stops + ",red".repeat(5_000) + ")'>x</p>", mode);
            assertEquals(2, spent(stops + ",red".repeat(10_000) + ")'>x</p>", mode) / (double) some, 0.1);
        }

        @ParameterizedTest
        @EnumSource(HiddenContentFilter.Mode.class)
        @DisplayName("many gradients with many stops are refused before they are read; those of a newsletter cost little")
        void manyGradients(HiddenContentFilter.Mode mode) {
            for (String name : List.of("linear-gradient", "LINEAR-GRADIENT", "linear-\\67 radient")) {
                String many = ("<p style='background:" + name + "(red" + ",#222 1%".repeat(40) + ");color:#fff'>x</p>").repeat(5_300);
                Document doc = Jsoup.parse(many);
                assertThrows(HiddenContentUndecidedException.class, () -> HiddenContentFilter.removeHidden(doc, mode));
            }
            String functions = "<p style='background:linear-gradient(red" + ",hsl(1 2% 3%/.5) 1%".repeat(40) + ")'>x</p>";
            assertThrows(HiddenContentUndecidedException.class, () -> spent(functions.repeat(2_600), mode));
            String some = "<p style='background:linear-gradient(to right,#123 0%,#234 50%,#345);color:#fff'>x</p>".repeat(300);
            assertTrue(spent(some, mode) < HtmlWork.MAX_STEPS / 25, "" + spent(some, mode));
        }

        @ParameterizedTest
        @EnumSource(HiddenContentFilter.Mode.class)
        @DisplayName("commas outside a gradient, and those of its colours, are no colour stops")
        void otherCommas(HiddenContentFilter.Mode mode) {
            String fonts = "font-family:a,b,c,d,e,f,g,h,i,j,k,l,m,n,o,p;";
            String card = "<div style=\"font-family:ui-sans-serif,system-ui,sans-serif,'Segoe UI, Emoji';box-shadow:0 0 0 0 rgba(0,0,0,0),"
                    + "0 10px 15px -3px rgba(0,0,0,.1),0 4px 6px -4px rgba(0,0,0,.1);transition:color .15s cubic-bezier(.4,0,.2,1);"
                    + "background-image:linear-gradient(to right,rgb(59,130,246),rgb(147,51,234));color:rgb(255,255,255)\"><p>Card</p></div>";
            for (String element : List.of("<p style='" + fonts + "x:gradient'>x</p>", "<p style='" + fonts + "width:1px\\9'>x</p>", card)) {
                String html = element.repeat(2_000_000 / element.length());
                assertTrue(spent(html, mode) < HtmlWork.MAX_STEPS / 4, element + spent(html, mode));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"linear-gradient(red%s)", "linear-gradient(red%s", "linear-gradient(\"(\n\",red%s)", "linear-gradient(rgb(0],red%s))",
                "linear-gradient(rgb(0,red%s", "linear-gradient(red)]%s)]linear-gradient(red%<s)", "url(linear-gradient(red%s))",
                "url(x'y),linear-gradient(red%s),url(x'y)", "linear-gr\\61 dient(red%s)", "/*(*/linear-gradient(red%s)",
                "var(--x,LINEAR-GRADIENT(red%s))"})
        @DisplayName("the colour stops of a gradient count however it is written")
        void stopsCount(String gradient) {
            String html = "<p style=\"background:" + gradient.formatted(",red".repeat(1_000)).replace("\"", "&quot;") + "\">x</p>";
            assertTrue(spent(html, HiddenContentFilter.Mode.PAGE) > 250 * 1_000, "" + spent(html, HiddenContentFilter.Mode.PAGE));
        }

        @ParameterizedTest
        @EnumSource(HiddenContentFilter.Mode.class)
        @DisplayName("a background with more layers than are read is not taken apart")
        void manyLayers(HiddenContentFilter.Mode mode) {
            String element = "<p style='color:#123;background:" + "url(a),".repeat(3_000) + "red;background-size:" + "1px,".repeat(2_000)
                    + "0;background-position:" + "0 0,".repeat(2_000) + "0'>TEXT</p>";
            Document doc = Jsoup.parse(element.repeat(22));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> HiddenContentFilter.removeHidden(doc, mode));
            // Its colour is not known: kept on a page, and not in mail.
            assertEquals(mode != HiddenContentFilter.Mode.MAIL, doc.text().contains("TEXT"));
        }

        @Test
        @DisplayName("what blocks may set is paid for by each element, up to a number of values")
        void unknownBlocksWork() {
            List<Long> spent = new ArrayList<>();
            for (int blocks : List.of(5, 10, 200)) {
                StringBuilder css = new StringBuilder("<style>p{background:" + "url(a),".repeat(60) + "#fff}");
                for (int i = 0; i < blocks; i++) {
                    css.append("@supports (gap:x").append(i).append("){p{background-image:linear-gradient(red,rgb(").append(i).append(",0,0))}}");
                }
                spent.add(spent(css + "</style>" + "<p>x</p>".repeat(20), HiddenContentFilter.Mode.MAIL));
            }
            assertTrue(spent.get(1) > 1.5 * spent.get(0) && spent.get(1) < 2.5 * spent.get(0), spent.toString());
            assertTrue(spent.get(2) < 5 * spent.get(1), spent.toString());
        }

        private long spent(String html) {
            var work = new HtmlWork();
            converter.convertMail(Jsoup.parse(html), 0, work);
            return HtmlWork.MAX_STEPS - work.left();
        }

        @Test
        @DisplayName("a large newsletter needs a small part of the work allowed")
        void largeNewsletter() {
            StringBuilder html = new StringBuilder("<style>");
            for (int i = 0; i < 400; i++) {
                html.append(".c").append(i).append(" td p, td.c").append(i).append("{color:red;background:#eee}");
            }
            html.append("td{padding:0}p{margin:0}a{color:blue}.h{display:none}</style><table>");
            for (int i = 0; i < 5000; i++) {
                html.append("<tr><td class='c").append(i % 400).append("'><p><a href=x>text</a></p></td></tr>");
            }
            assertTrue(spent(html + "</table>") < HtmlWork.MAX_STEPS / 2, () -> "" + spent(html + "</table>"));
        }
    }

    @Nested
    @DisplayName("!important in one style attribute")
    class Importance {

        @Test
        @DisplayName("an important declaration beats a later normal one: the text is shown, so it is kept")
        void importantVisibleBeatsLaterHidden() {
            var doc = Jsoup.parse("<p>VISIBLE</p><p style=\"visibility:visible!important;visibility:hidden\">SHOWN</p>");
            HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.VISIBLE);
            assertTrue(doc.text().contains("SHOWN"), doc.text());
            assertEquals("visible", HiddenContentFilter.declarations("visibility:visible !IMPORTANT ; visibility:hidden").get("visibility"));
        }

        @Test
        @DisplayName("an important hidden declaration beats a later normal visible one: the text is removed")
        void importantHiddenBeatsLaterVisible() {
            var doc = Jsoup.parse("<p>VISIBLE</p><p style=\"visibility:hidden ! important;visibility:visible\">GONE</p>");
            HiddenContentFilter.removeHidden(doc, HiddenContentFilter.Mode.VISIBLE);
            assertFalse(doc.text().contains("GONE"), doc.text());
        }

        @Test
        @DisplayName("an invalid value is dropped, as a browser drops it, and claims no priority")
        void invalidValuesClaimNoPriority() {
            assertEquals("transparent", HiddenContentFilter.declarations("color:bogus!important;color:transparent").get("color"));
            assertEquals("hidden", HiddenContentFilter.declarations("visibility:bogus!important;visibility:hidden").get("visibility"));
            assertEquals("hidden", HiddenContentFilter.declarations("visibility:hidden;visibility:bogus").get("visibility"));
            assertEquals("none", HiddenContentFilter.declarations("display:none;display:bogus").get("display"));
            assertEquals("none", HiddenContentFilter.declarations("display:bogus!important;display:none").get("display"));
            // Valid values keep their priority.
            assertEquals("block", HiddenContentFilter.declarations("display:block!important;display:none").get("display"));
            assertEquals("-webkit-box", HiddenContentFilter.declarations("display:none;display:-webkit-box").get("display"));
        }

        @Test
        @DisplayName("among equals the last one still wins")
        void lastAmongEqualsWins() {
            assertEquals("hidden", HiddenContentFilter.declarations("visibility:visible;visibility:hidden").get("visibility"));
            assertEquals("hidden",
                    HiddenContentFilter.declarations("visibility:visible!important;visibility:hidden!important").get("visibility"));
        }
    }
}
