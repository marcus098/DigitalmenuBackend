package com.modules.filemodule.configuration;

import com.axiomgroup.storage.config.AxiomStorageAutoConfiguration;
import com.axiomgroup.storage.config.AxiomStorageProperties;
import com.axiomgroup.storage.service.AxiomBucketService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/**
 * Backblaze B2 (API S3) con axiom-storage-starter.
 * <p>
 * Usa le property storiche del progetto, senza {@code axiom.storage.*} (l'autoconfigurazione dello starter resta spenta
 * perché {@code axiom.storage.endpoint} non è impostata):
 * {@code bucket.s3.endpoint}, {@code bucket.s3.region}, {@code bucket.s3.accesskey}, {@code bucket.s3.secretkey}
 * (env {@code BUCKET_S3_*}) e {@code bucket.images.name} come bucket di default.
 * <p>
 * Il client S3 è quello dello starter: checksum solo "quando richiesti" (WHEN_REQUIRED), indispensabile con Backblaze
 * dall'AWS SDK 2.30 in poi (che altrimenti invia checksum CRC32 non supportati). Indirizzamento "virtual host" come
 * prima della migrazione ({@code path-style} spento): chiavi degli oggetti e URL firmati invariati.
 */
@Configuration
public class StorageConfiguration {

    @Bean
    public AxiomStorageProperties digitalmenuStorageProperties(
            @Value("${bucket.s3.endpoint}") String endpoint,
            @Value("${bucket.s3.region}") String region,
            @Value("${bucket.s3.accesskey}") String accessKey,
            @Value("${bucket.s3.secretkey}") String secretKey,
            @Value("${bucket.images.name}") String defaultBucket,
            // Solo per storage locali (MinIO, SeaweedFS) che non risolvono "bucket.host": in produzione resta spento
            @Value("${bucket.s3.path-style:false}") boolean pathStyle) {
        AxiomStorageProperties props = new AxiomStorageProperties();
        props.setEndpoint(endpoint);
        props.setRegion(region);
        props.setAccessKey(accessKey);
        props.setSecretKey(secretKey);
        props.setBucketName(defaultBucket);
        props.setPathStyleAccessEnabled(pathStyle);
        return props;
    }

    @Bean(destroyMethod = "close")
    public S3Client s3Client(AxiomStorageProperties props) {
        return AxiomStorageAutoConfiguration.buildS3Client(props);
    }

    @Bean(destroyMethod = "close")
    public S3Presigner s3Presigner(AxiomStorageProperties props) {
        return S3Presigner.builder()
                .endpointOverride(AxiomStorageAutoConfiguration.endpointUri(props.getEndpoint()))
                .region(Region.of(props.getRegion().trim()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(props.getAccessKey(), props.getSecretKey())))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(props.isPathStyleAccessEnabled())
                        .build())
                .build();
    }

    @Bean
    public AxiomBucketService axiomBucketService(S3Client s3Client, S3Presigner s3Presigner, AxiomStorageProperties props) {
        return new AxiomBucketService(s3Client, s3Presigner, props);
    }
}
