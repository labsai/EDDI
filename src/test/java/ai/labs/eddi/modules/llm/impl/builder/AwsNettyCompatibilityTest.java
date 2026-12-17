/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.builder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * The Bedrock provider streams through the AWS SDK's {@code netty-nio-client},
 * on the Netty that Quarkus manages. The AWS SDK is built and tested against
 * Netty 4.1, while Quarkus 4 ships Netty 4.2, and AWS does not support that
 * pairing officially yet (aws/aws-sdk-java-v2#6757). Its default client works
 * on 4.2: it was checked with real HTTP and TLS exchanges when EDDI moved to
 * Quarkus 4. This test builds that client, so a Netty or AWS SDK bump that
 * breaks the pairing fails the build instead of the first Bedrock call in a
 * deployment.
 * <p>
 * The client is loaded reflectively because {@code netty-nio-client} is a
 * runtime dependency of the Bedrock module, not a compile-time one.
 */
class AwsNettyCompatibilityTest {

    @Test
    @DisplayName("the AWS SDK's Netty client links against the Netty the build resolves")
    void defaultClientLinksAgainstTheResolvedNetty() throws Exception {
        Class<?> clientClass = Class.forName("software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient");
        AutoCloseable client = null;
        try {
            client = (AutoCloseable) clientClass.getMethod("create").invoke(null);
        } catch (Throwable t) {
            // As in ReactorNettyNettyCompatibilityTest: only a linkage failure is the
            // incompatibility. Opening the NIO selector needs a loopback socket pair,
            // which sandboxed runners can refuse after every class has resolved.
            for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
                if (c instanceof LinkageError) {
                    fail("the AWS SDK's netty-nio-client and the resolved Netty are on incompatible lines", t);
                }
            }
        } finally {
            if (client != null) {
                client.close();
            }
        }
    }
}
