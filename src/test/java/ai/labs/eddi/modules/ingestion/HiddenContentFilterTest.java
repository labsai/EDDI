/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
                "<style>@container (min-width:0){.a{display:none}}</style><div class=\"a\">KEPT</div>"})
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
                "<div style=\"margin-left:-9999px;border-left-width:calc(9999px + 1em)\">KEPT</div>",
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
                "<div style=\"margin-left:-9999px;position:absolute;left:100%\">KEPT</div>",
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
                "<style>.f{opacity:0;animation:fade 1s forwards}</style><div class=\"f\">KEPT</div>",
                "<style>.r{height:0;opacity:.9;text-indent:2em;transform:scale(1)}</style><div class=\"r\">KEPT</div>",
                "<div style=\"background:midnightblue\"><span style=\"color:ivory\">KEPT</span></div>",
                "<div style=\"background:#111\"><div style=\"background:hsla(0,0%,100%,.1);color:#fff\">KEPT</div></div>",
                "<p style=\"color:hsl(210 50% 40%)\">KEPT</p>",
                "<style>@media (max-width:600px){ .m{display:none} }</style><div class=\"m\">KEPT</div>",
                "<style>.d:hover{display:none}</style><div class=\"d\">KEPT</div>",
                "<style>.e::before{display:none}</style><div class=\"e\">KEPT</div>",
                "<style>.f{display:block}</style><div class=\"f\">KEPT</div>",
                "<div style=\"visibility:hidden\"><span style=\"visibility:visible\">KEPT</span></div>",
                "<div style=\"margin-left:-9999px;float:left;float:bogus\">KEPT</div>",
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
                "<div style=\"clip-path:inset(50%);animation:reveal 1s forwards\">KEPT</div>",
                "<style>.c{clip-path:inset(100% 0 0 0);animation:reveal 1s forwards}</style><div class=\"c\">KEPT</div>",
                "<div style=\"filter:opacity(.9) blur(0)\">KEPT</div>",
                "<div style=\"filter:grayscale(0)\">KEPT</div>",
                "<div style=\"filter:blur(-1px) opacity(0)\">KEPT</div>",
                "<div style=\"filter:opacity(0) blur(5)\">KEPT</div>",
                "<div style=\"filter:opacity(0) blur(5%)\">KEPT</div>",
                "<div style=\"filter:opacity(0) sepia(1px)\">KEPT</div>",
                "<div style=\"filter:opacity(0) contrast(-1)\">KEPT</div>",
                "<div style=\"filter:opacity(0) hue-rotate(90)\">KEPT</div>",
                "<div style=\"filter:opacity(0) drop-shadow(1px)\">KEPT</div>",
                "<div style=\"filter:opacity(0) drop-shadow(1px red 1px)\">KEPT</div>",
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
                "<h1 style=\"background-image:url(a.png),linear-gradient(red,rgb(0,0,calc(200 + 5)));background-clip:text;"
                        + "color:transparent\">KEPT</h1>",
                "<h1 style=\"color:transparent;background:red!important;background-image:linear-gradient(red,blue)!important;"
                        + "background-clip:text!important\">KEPT</h1>",
                "<h1 style=\"background:url(foil.png);background-clip:text;color:transparent\">KEPT</h1>"})
        @DisplayName("an override or a contrasting colour keeps the text, in both modes")
        void kept(String html) {
            assertTrue(page(html).contains("KEPT"), page(html));
            assertTrue(mail(html).contains("KEPT"), mail(html));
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
    @DisplayName("the selector reader: rightmost compound, escapes, state pseudo-classes and pseudo-elements")
    void selectorReader() {
        var compound = HiddenStylesheetRules.rightmostCompound("body > div.Outer  td#Cell.x.y:nth-child(2)[data-q]");
        assertEquals("td", compound.tag());
        assertEquals("cell", compound.id());
        assertEquals(Set.of("x", "y"), compound.classes());
        assertNull(HiddenStylesheetRules.rightmostCompound("a:hover"));
        assertNull(HiddenStylesheetRules.rightmostCompound("p::after"));
        assertEquals(Set.of("abc"), HiddenStylesheetRules.rightmostCompound(".\\61 bc").classes());
        assertEquals(2, HiddenStylesheetRules.splitTopLevel(".a, :is(.b, .c)").size());
        assertEquals(Set.of("data-q"), compound.attributes());
        assertEquals(1, compound.structural().size());
        assertEquals(Set.of("lang"), HiddenStylesheetRules.rightmostCompound("[ LANG |= x-hidden ]").attributes());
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

        @Test
        @DisplayName("a pseudo-class this reader does not evaluate still widens the match (fails toward removing)")
        void unknownPseudoWidens() {
            String out = styled("p:nth-of-type(2){display:none}", "<p>FIRST</p><p>SECOND</p>");
            assertFalse(out.contains("FIRST") || out.contains("SECOND"));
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
        @DisplayName("a condition written many times is one condition, and the rule still hides")
        void repeatedPseudoClassesAreOneCondition() {
            String selector = "p" + ":nth-child(n+1)".repeat(5000) + ":first-child";
            assertEquals(2, HiddenStylesheetRules.rightmostCompound(selector).structural().size());

            String out = converter.convertMail("<style>" + selector + "{display:none}</style><div><p>GONE</p><p>KEPT</p></div>", 0);
            assertFalse(out.contains("GONE"), out);
            assertTrue(out.contains("KEPT"), out);
        }

        @Test
        @DisplayName("conditions beyond the limit are left out, so the rule hides more, never less")
        void conditionsBeyondTheLimitStillHide() {
            StringBuilder positions = new StringBuilder("p");
            for (int i = 0; i < 500; i++) {
                positions.append(":nth-child(n-").append(i).append(')');
            }
            positions.append(":nth-child(0)");
            assertEquals(HiddenStylesheetRules.MAX_STRUCTURAL, HiddenStylesheetRules.rightmostCompound(positions.toString()).structural().size());
            StringBuilder attributes = new StringBuilder("p");
            for (int i = 0; i < 500; i++) {
                attributes.append("[a").append(i).append(']');
            }
            var compound = HiddenStylesheetRules.rightmostCompound(attributes.toString());
            assertEquals(HiddenStylesheetRules.MAX_ATTRIBUTES, compound.attributes().size());

            String out = converter.convertMail("<style>" + positions + "{display:none}</style><div>VISIBLE</div><p>GONE</p>", 0);
            assertTrue(out.contains("VISIBLE"), out);
            assertFalse(out.contains("GONE"), out);
        }

        @Test
        @DisplayName("a document that takes too long is refused, not passed on with its hidden text")
        void exceedingTheTimeIsRefused() {
            String html = "<style>.a{display:none}</style><p class=\"a\">HIDDEN</p>" + "<b>x</b>".repeat(1000);
            long step = HiddenStylesheetRules.MAX_MATCHING_TIME.toNanos() / 2;
            var slow = new AtomicLong();
            assertThrows(HiddenContentUndecidedException.class,
                    () -> HiddenStylesheetRules.removeMatching(Jsoup.parse(html), () -> slow.getAndAdd(step)));

            var doc = Jsoup.parse(html);
            var quick = new AtomicLong();
            assertEquals(1, HiddenStylesheetRules.removeMatching(doc, quick::getAndIncrement));
            assertFalse(doc.body().text().contains("HIDDEN"));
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
