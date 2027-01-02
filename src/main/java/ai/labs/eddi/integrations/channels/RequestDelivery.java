/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;

/**
 * What a failed request to a chat platform, or to an A2A peer, says about the
 * message it carried.
 *
 * @since 6.8.0
 */
public final class RequestDelivery {

    private RequestDelivery() {
    }

    /**
     * Whether the platform may have taken the message although the request failed:
     * the connection was lost, or the wait ended, after the request may have left.
     * Sending it again could then post it twice. {@code false} only for a
     * connection that was never made (refused, unresolved host, no route, connect
     * timeout), anywhere in the chain of causes. A failed TLS handshake is not on
     * that list: the JDK client reports one also when a renegotiation fails after
     * the server read the request.
     */
    public static boolean mayHaveBeenAccepted(Throwable failure) {
        // Bounded, so a cyclic chain of causes cannot loop.
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 16; depth++, t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof UnknownHostException || t instanceof NoRouteToHostException
                    || t instanceof HttpConnectTimeoutException) {
                return false;
            }
        }
        return true;
    }
}
