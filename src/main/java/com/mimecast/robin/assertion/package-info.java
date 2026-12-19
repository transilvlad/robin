/**
 * The core framework for asserting the results of test cases.
 *
 * <p>Client deliveries end with a call to Assert class.
 * <br>If any assertions are configured it will run them.
 *
 * <p>The idea is to have a language agnostic way of configuring smoke tests that can be automated.
 * <br>Cases can be executed via Maven with:
 * <pre>
 *     mvn clean -D test="cases.*" test
 * </pre>
 *
 * <p>See doc/testing/case-smtp.md for every option.
 *
 * <h2>Example configuration:</h2>
 * <pre>
 *     assertions: {
 * </pre>
 *
 * <p>Protocol assertions check that the replies got were expected: [COMMAND, regex] and, for a
 * command sent more than once, an optional any, all, none or index of the reply to check.
 * <pre>
 *         protocol: [
 *             ["MAIL", "250 Sender OK"],
 *             ["RCPT", "250 Recipient OK", "all"],
 *             ["DATA", "^250"],
 *             ["DATA", "Received OK"]
 *         ],
 * </pre>
 *
 * <p><b>Session protocol assertions:</b>
 * <ul>
 *     <li><b>SMTP</b> - Initial connection response.
 *     <li><b>EHLO</b>
 *     <li><b>STARTTLS</b>
 *     <li><b>TLS</b> - Successful handshake protocol / cipher.
 *     <li><b>SHLO</b> - Post STARTTLS EHLO response.
 *     <li><b>XCLIENT</b>
 *     <li><b>XHLO</b> - Post XCLIENT EHLO response.
 *     <li><b>AUTH</b>
 *     <li><b>RSET</b>
 *     <li><b>HELP</b>
 *     <li><b>QUIT</b>
 * </ul>
 *
 * <p><b>Envelope protocol assertions:</b>
 * <ul>
 *     <li><b>MAIL</b>
 *     <li><b>RCPT</b>
 *     <li><b>DATA/BDAT</b> - Mutually exclusive.
 * </ul>
 *
 * <p>Timing assertions check that each reply to a command came within a number of milliseconds of
 * the client's previous step: [COMMAND, maxMillis].
 * <pre>
 *         timing: [
 *             ["DATA", 5000]
 *         ],
 * </pre>
 *
 * <p>External assertions with configurable polling, of a type: logs, humio, request or imap.
 * <pre>
 *         external: [
 *           {
 *             type: "logs",
 *             wait: 5,
 *             delay: 5,
 *             retry: 3,
 *             verify: ["MTAEMAILEXPLODE"],
 *             match: [
 *               ["MTAEMAILEXPLODE", "Skel=Aph-"]
 *             ],
 *             refuse: [
 *               ["java.lang.NullPointerException"]
 *             ],
 *             compare: [
 *               { pattern: "recipients=(\\d+)", op: "&gt;=", value: 1 }
 *             ]
 *           }
 *         ]
 * </pre>
 *
 * <ul>
 *     <li><b>wait</b> - <i>(Integer, Seconds)</i> [default: 0] Initial wait before the first attempt.
 *     <li><b>delay</b> - <i>(Integer, Seconds)</i> [default: 0] Delay between attempts.
 *     <li><b>retry</b> - <i>(Integer, Attempts)</i> [default: 1, min: 1] How many times to attempt it.
 *     <li><b>verify</b> - <i>(List, String, Regex)</i> List of regex matches to verify bottom most needed logs received. Provides stability when MTA takes more time.
 *     <li><b>match</b>  - <i>(List of List, String, Regex)</i> Regex assertions to run against log lines. Multiple expressions can run on the same line. All must match.
 *     <li><b>refuse</b> - <i>(List of List, String, Regex)</i> The opposite of match. Will stop and error on first match.
 *     <li><b>compare</b> - <i>(List of Map)</i> The number the pattern reads (its first group, or the whole match) from
 *     the first line it matches must hold against value: ==, !=, &lt;, &lt;=, &gt; or &gt;=. Checked once verify matches.
 * </ul>
 *
 * <p>An imap assertion can also expect a number of copies of the message with <b>count</b>, failing
 * when more arrive.
 *
 * <pre>
 *     }
 * </pre>
 */
package com.mimecast.robin.assertion;
