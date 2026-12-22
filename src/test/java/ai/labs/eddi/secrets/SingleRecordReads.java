/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;

import java.time.Instant;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * For a test that mocks {@link ISecretProvider} and stubs {@code getMetadata}
 * and {@code resolve}: answers {@link ISecretProvider#resolveWithMetadata}, the
 * one read {@link SecretResolver} resolves a value through, from those two
 * stubs, as the vault answers it from one record. The record's metadata is read
 * first and handed to the check, and the value is read only when the check
 * passes, so {@code verify(provider, never()).resolve(...)} still means
 * "nothing was decrypted". Each read counts one {@code getMetadata} and at most
 * one {@code resolve} call. A {@code getMetadata} left unstubbed (it answers
 * {@code null}) reads as a record without a checksum, open to every agent: the
 * stand-in for a test that is not about grants.
 */
public final class SingleRecordReads {

    private SingleRecordReads() {
    }

    /** Stubs {@code provider}'s single-record read over its other two stubs. */
    public static void composedFrom(ISecretProvider provider) {
        try {
            lenient().when(provider.resolveWithMetadata(any(), any())).thenAnswer(invocation -> {
                SecretReference reference = invocation.getArgument(0);
                if (reference == null) {
                    return null; // a stubbing call, with matchers
                }
                SecretMetadata stubbed = provider.getMetadata(reference);
                SecretMetadata metadata = stubbed != null
                        ? stubbed
                        : new SecretMetadata(reference.tenantId(), reference.keyName(), Instant.EPOCH, null, null, null, null, null);
                Consumer<SecretMetadata> beforeDecrypt = invocation.getArgument(1);
                if (beforeDecrypt != null) {
                    beforeDecrypt.accept(metadata);
                }
                return new ISecretProvider.ResolvedSecret(provider.resolve(reference), metadata);
            });
        } catch (ISecretProvider.SecretNotFoundException | ISecretProvider.SecretProviderException e) {
            throw new IllegalStateException(e);
        }
    }
}
