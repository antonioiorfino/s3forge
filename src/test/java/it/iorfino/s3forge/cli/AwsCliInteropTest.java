package it.iorfino.s3forge.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import it.iorfino.s3forge.S3Forge;
import it.iorfino.s3forge.support.AwsClientFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * End-to-end interoperability tests that drive S3Forge through the AWS CLI.
 *
 * <p>The whole class is skipped when the {@code aws} executable is not on the PATH, so the suite
 * stays portable across developer machines. In CI the CLI is installed before running the build.
 *
 * <p>Each test starts from a clean in-memory S3Forge instance bound to an ephemeral port, runs one
 * or more {@code aws s3} commands against it, and verifies the resulting state through the AWS SDK
 * v2 client. This validates the S3 protocol itself, not just the Java SDK's view of it.
 */
class AwsCliInteropTest {

    /** Running S3Forge instance shared by all tests in this class. */
    private static S3Forge forge;

    /** AWS SDK v2 client used to prepare and verify server-side state. */
    private static S3Client client;

    /** Base endpoint URL of the running S3Forge instance. */
    private static String endpoint;

    /**
     * Starts S3Forge on an ephemeral port and skips the whole class when the AWS CLI is not
     * available on the PATH.
     *
     * @throws IOException if the server fails to start
     */
    @BeforeAll
    static void setup() throws IOException {
        assumeTrue(
                isAwsCliAvailable(), "AWS CLI not found on PATH, skipping interoperability tests");

        forge = S3Forge.builder().port(0).inMemory().build();
        forge.start();
        endpoint = "http://localhost:" + forge.port();
        client = AwsClientFactory.forPort(forge.port());
    }

    /** Stops S3Forge and closes the SDK client, ignoring nulls in case setup failed. */
    @AfterAll
    static void teardown() {
        if (client != null) client.close();
        if (forge != null) forge.close();
    }

    /**
     * Probes whether the {@code aws} executable is available on the PATH.
     *
     * @return {@code true} if {@code aws --version} exits successfully within 10 seconds
     */
    private static boolean isAwsCliAvailable() {
        try {
            Process p = new ProcessBuilder("aws", "--version").redirectErrorStream(true).start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    /**
     * Result of a single AWS CLI invocation.
     *
     * @param exitCode process exit code
     * @param output combined stdout and stderr of the process
     */
    private record CliResult(int exitCode, String output) {

        /**
         * Asserts that the command exited with code {@code 0}.
         *
         * @param context human-readable description of the command, used in the failure message
         */
        void assertSuccess(String context) {
            assertEquals(0, exitCode, context + " failed with output:\n" + output);
        }
    }

    /**
     * Runs the AWS CLI with fake credentials and the S3Forge endpoint appended.
     *
     * @param args command and arguments, e.g. {@code "s3", "mb", "s3://bucket"}
     * @return the command result
     * @throws IOException if the process cannot be started or its streams cannot be read
     * @throws InterruptedException if the current thread is interrupted while waiting
     */
    private static CliResult runAws(String... args) throws IOException, InterruptedException {
        return runAwsWithStdin(null, args);
    }

    /**
     * Runs the AWS CLI, optionally feeding {@code stdin} to the process. {@code stdin == null}
     * means the process inherits no input (closed stdin).
     *
     * <p>The command is always augmented with {@code --endpoint-url} pointing at the running
     * S3Forge instance, and the environment is populated with fake AWS credentials and region.
     *
     * @param stdin bytes to write to the process stdin, or {@code null} for no input
     * @param args command and arguments, e.g. {@code "s3", "cp", "-", "s3://bucket/key"}
     * @return the command result
     * @throws IOException if the process cannot be started or its streams cannot be read
     * @throws InterruptedException if the current thread is interrupted while waiting
     */
    private static CliResult runAwsWithStdin(byte[] stdin, String... args)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add("aws");
        cmd.addAll(List.of(args));
        cmd.add("--endpoint-url");
        cmd.add(endpoint);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("AWS_ACCESS_KEY_ID", "test");
        pb.environment().put("AWS_SECRET_ACCESS_KEY", "test");
        pb.environment().put("AWS_DEFAULT_REGION", "us-east-1");
        pb.redirectErrorStream(true);

        Process p = pb.start();
        try (OutputStream os = p.getOutputStream()) {
            if (stdin != null) {
                os.write(stdin);
            }
        }
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = p.waitFor();
        return new CliResult(exit, output);
    }

    // --- helpers SDK per preparare/verificare lo stato ---

    /**
     * Creates a bucket through the AWS SDK.
     *
     * @param bucket bucket name
     */
    private static void createBucket(String bucket) {
        client.createBucket(b -> b.bucket(bucket));
    }

    /**
     * Uploads an object through the AWS SDK.
     *
     * @param bucket bucket name
     * @param key object key
     * @param data object payload
     */
    private static void putObjectViaSdk(String bucket, String key, byte[] data) {
        client.putObject(
                PutObjectRequest.builder().bucket(bucket).key(key).build(),
                RequestBody.fromBytes(data));
    }

    /**
     * Downloads an object through the AWS SDK.
     *
     * @param bucket bucket name
     * @param key object key
     * @return the object payload
     */
    private static byte[] getObjectViaSdk(String bucket, String key) {
        return client.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
                .asByteArray();
    }

    // --- test ---

    /**
     * Verifies that {@code aws s3 mb} creates a bucket and {@code aws s3 rb} deletes it, checking
     * the side effects through the AWS SDK.
     *
     * @throws Exception if the CLI invocation fails
     */
    @Test
    void mbCreatesBucketAndRbDeletesIt() throws Exception {
        String bucket = "cli-interop-mb-rb";

        CliResult mb = runAws("s3", "mb", "s3://" + bucket);
        mb.assertSuccess("aws s3 mb");

        assertTrue(
                client.listBuckets().buckets().stream().anyMatch(b -> b.name().equals(bucket)),
                "bucket should exist after aws s3 mb");

        CliResult rb = runAws("s3", "rb", "s3://" + bucket);
        rb.assertSuccess("aws s3 rb");

        assertTrue(
                client.listBuckets().buckets().stream().noneMatch(b -> b.name().equals(bucket)),
                "bucket should be gone after aws s3 rb");
    }

    /**
     * Verifies {@code aws s3 cp} in all three directions: local file to S3, S3 to local file, and
     * S3 to stdout.
     *
     * @param tempDir temporary directory provided by JUnit for local files
     * @throws Exception if the CLI invocation fails
     */
    @Test
    void cpUploadsAndDownloads(@TempDir Path tempDir) throws Exception {
        String bucket = "cli-interop-cp";
        createBucket(bucket);

        String payload = "hello from the aws cli";
        Path src = tempDir.resolve("hello.txt");
        Files.writeString(src, payload);

        // upload: locale -> S3
        CliResult upload = runAws("s3", "cp", src.toString(), "s3://" + bucket + "/hello.txt");
        upload.assertSuccess("aws s3 cp (upload)");
        assertEquals(
                payload, new String(getObjectViaSdk(bucket, "hello.txt"), StandardCharsets.UTF_8));

        // download: S3 -> file locale
        Path dst = tempDir.resolve("downloaded.txt");
        CliResult download = runAws("s3", "cp", "s3://" + bucket + "/hello.txt", dst.toString());
        download.assertSuccess("aws s3 cp (download)");
        assertEquals(payload, Files.readString(dst));

        // download: S3 -> stdout
        CliResult stdout = runAws("s3", "cp", "s3://" + bucket + "/hello.txt", "-");
        stdout.assertSuccess("aws s3 cp (stdout)");
        assertTrue(stdout.output().contains(payload), "stdout should contain the object payload");
    }

    /**
     * Verifies that {@code aws s3 cp - s3://bucket/key} uploads data read from stdin.
     *
     * @throws Exception if the CLI invocation fails
     */
    @Test
    void cpUploadsFromStdin() throws Exception {
        String bucket = "cli-interop-stdin";
        createBucket(bucket);

        byte[] payload = "uploaded via stdin".getBytes(StandardCharsets.UTF_8);
        CliResult upload =
                runAwsWithStdin(payload, "s3", "cp", "-", "s3://" + bucket + "/stdin.txt");
        upload.assertSuccess("aws s3 cp (stdin upload)");
        assertEquals(
                new String(payload, StandardCharsets.UTF_8),
                new String(getObjectViaSdk(bucket, "stdin.txt"), StandardCharsets.UTF_8));
    }

    /**
     * Verifies {@code aws s3 ls} on the bucket root and on a prefix.
     *
     * @throws Exception if the CLI invocation fails
     */
    @Test
    void lsListsRootAndPrefix() throws Exception {
        String bucket = "cli-interop-ls";
        createBucket(bucket);
        putObjectViaSdk(bucket, "root.txt", "root".getBytes(StandardCharsets.UTF_8));
        putObjectViaSdk(bucket, "prefix/a.txt", "a".getBytes(StandardCharsets.UTF_8));
        putObjectViaSdk(bucket, "prefix/b.txt", "b".getBytes(StandardCharsets.UTF_8));

        CliResult root = runAws("s3", "ls", "s3://" + bucket + "/");
        root.assertSuccess("aws s3 ls (root)");
        assertTrue(root.output().contains("root.txt"), "root listing should contain root.txt");
        assertTrue(root.output().contains("prefix/"), "root listing should contain the prefix");

        CliResult prefix = runAws("s3", "ls", "s3://" + bucket + "/prefix/");
        prefix.assertSuccess("aws s3 ls (prefix)");
        assertTrue(prefix.output().contains("a.txt"), "prefix listing should contain a.txt");
        assertTrue(prefix.output().contains("b.txt"), "prefix listing should contain b.txt");
    }

    /**
     * Verifies that {@code aws s3 rm} deletes an object, checking the side effect through the AWS
     * SDK.
     *
     * @throws Exception if the CLI invocation fails
     */
    @Test
    void rmDeletesObject() throws Exception {
        String bucket = "cli-interop-rm";
        createBucket(bucket);
        putObjectViaSdk(bucket, "to-delete.txt", "x".getBytes(StandardCharsets.UTF_8));

        CliResult rm = runAws("s3", "rm", "s3://" + bucket + "/to-delete.txt");
        rm.assertSuccess("aws s3 rm");

        assertThrows(
                NoSuchKeyException.class,
                () ->
                        client.headObject(
                                HeadObjectRequest.builder()
                                        .bucket(bucket)
                                        .key("to-delete.txt")
                                        .build()),
                "object should be gone after aws s3 rm");
    }

    /**
     * Verifies that {@code aws s3 sync} uploads a local directory to a prefix in the bucket.
     *
     * @param tempDir temporary directory provided by JUnit for the local source directory
     * @throws Exception if the CLI invocation fails
     */
    @Test
    void syncUploadsDirectoryToPrefix(@TempDir Path tempDir) throws Exception {
        String bucket = "cli-interop-sync";
        createBucket(bucket);

        Path srcDir = tempDir.resolve("src");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("a.txt"), "aaa");
        Files.writeString(srcDir.resolve("b.txt"), "bbb");

        CliResult sync = runAws("s3", "sync", srcDir.toString(), "s3://" + bucket + "/prefix/");
        sync.assertSuccess("aws s3 sync");

        List<String> keys =
                client
                        .listObjectsV2(
                                ListObjectsV2Request.builder()
                                        .bucket(bucket)
                                        .prefix("prefix/")
                                        .build())
                        .contents()
                        .stream()
                        .map(o -> o.key())
                        .toList();
        assertTrue(keys.contains("prefix/a.txt"), "sync should upload a.txt");
        assertTrue(keys.contains("prefix/b.txt"), "sync should upload b.txt");
    }

    /**
     * Verifies that a multipart upload triggered by the AWS CLI (above its 8 MB threshold)
     * preserves the object size.
     *
     * @param tempDir temporary directory provided by JUnit for the local large file
     * @throws Exception if the CLI invocation fails
     */
    @Test
    void cpMultipartAboveEightMegabytes(@TempDir Path tempDir) throws Exception {
        String bucket = "cli-interop-multipart";
        createBucket(bucket);

        // AWS CLI switches to multipart above 8 MB by default.
        byte[] data = new byte[9 * 1024 * 1024];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 251);
        }
        Path large = tempDir.resolve("large.bin");
        Files.write(large, data);

        CliResult upload = runAws("s3", "cp", large.toString(), "s3://" + bucket + "/large.bin");
        upload.assertSuccess("aws s3 cp (multipart)");

        long size =
                client.headObject(
                                HeadObjectRequest.builder().bucket(bucket).key("large.bin").build())
                        .contentLength();
        assertEquals(data.length, size, "multipart upload should preserve object size");
    }
}
