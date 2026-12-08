package com.kasakollective.sqlmcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import org.junit.jupiter.api.Test;

/**
 * Validates the signer against the worked example in the AWS documentation
 * "Authenticating Requests: AWS Signature Version 4" (ListUsers example):
 * SignedHeaders=content-type;host;x-amz-date with signature
 * 5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7
 */
class SigV4SignerTest {

    @Test
    void matchesAwsDocumentationExample() {
        SigV4Signer signer = new SigV4Signer(
                "AKIDEXAMPLE",
                "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY",
                "us-east-1",
                "iam",
                null);
        URI uri = URI.create("https://iam.amazonaws.com/?Action=ListUsers&Version=2010-05-08");
        SigV4Signer.SignedRequest signed = signer.sign(
                "GET",
                uri,
                "application/x-www-form-urlencoded; charset=utf-8",
                new byte[0],
                Instant.parse("2015-08-30T12:36:00Z"));

        assertEquals("20150830T123600Z", signed.headers().get("x-amz-date"));
        assertTrue(
                signed.authorization().contains(
                        "Credential=AKIDEXAMPLE/20150830/us-east-1/iam/aws4_request"),
                signed.authorization());
        assertTrue(
                signed.authorization().contains("SignedHeaders=content-type;host;x-amz-date"),
                signed.authorization());
        assertTrue(
                signed.authorization().contains(
                        "Signature=5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7"),
                signed.authorization());
    }

    @Test
    void emptyPayloadHashIsTheKnownSha256OfEmptyInput() {
        assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                SigV4Signer.sha256Hex(new byte[0]));
        assertEquals("hello".getBytes(StandardCharsets.UTF_8).length, 5);
    }

    @Test
    void canonicalUriKeepsRootAndEncodesDetailStar() {
        assertEquals("/", SigV4Signer.canonicalUri(URI.create("https://iam.amazonaws.com/?Action=ListUsers")));
        assertEquals("/salesinvoice/%2A",
                SigV4Signer.canonicalUri(URI.create("https://api.sql.my/salesinvoice/*?docno=IV-1")));
        assertEquals("/salesinvoice",
                SigV4Signer.canonicalUri(URI.create("https://api.sql.my/salesinvoice?offset=0")));
    }

    @Test
    void queryComponentEncodingKeepsWireWildcardsButEncodesSpaces() {
        // Wire encoding (SQL API): '*' and '~' stay literal, space becomes %20.
        assertEquals("2026-01-01~2026-01-31", SqlAccountClient.encodeQueryComponent("2026-01-01~2026-01-31"));
        assertEquals("*testing*", SqlAccountClient.encodeQueryComponent("*testing*"));
        assertEquals("a%20b%26c", SqlAccountClient.encodeQueryComponent("a b&c"));
        // Canonical encoding (SigV4): strict RFC 3986.
        assertEquals("%2A", SigV4Signer.encodeRfc3986("*"));
        assertEquals("%2A%20~", SigV4Signer.encodeRfc3986("* ~"));
    }
}
