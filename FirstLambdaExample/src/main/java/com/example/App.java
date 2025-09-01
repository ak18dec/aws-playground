package com.example;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.example.model.User;
import com.opencsv.CSVReader;
import com.opencsv.exceptions.CsvValidationException;
import org.apache.commons.lang3.StringUtils;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.IOException;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Map;

public class App implements RequestHandler<S3Event, String> {

    private final DynamoDbClient dynamoDbClient = DynamoDbClient.create();
    private final S3Client s3Client = S3Client.create();
    private final String USERS_TABLE_NAME = "Users";
    private final String ERROR_BUCKET = "ankit-error-bucket";

    @Override
    public String handleRequest(S3Event s3Event, Context context) {

        s3Event.getRecords().forEach(record -> {
            final String bucket = record.getS3().getBucket().getName();
            final String key = record.getS3().getObject().getKey();
            context.getLogger().log("Processing file: " + key + " from bucket: " + bucket);

            GetObjectRequest getObjectRequest = GetObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .build();

            try(ResponseInputStream<GetObjectResponse> s3Stream = s3Client.getObject(getObjectRequest)) {
                if(key.endsWith(".csv")) {
                    processCsv(s3Stream, key, context);
                }else {
                    context.getLogger().log("Unsupported file format: " + key);
                }
            }catch (Exception e) {
                context.getLogger().log("Error processing file: " + e.getMessage());
            }
        });
        return "Success";
    }

    private void processCsv(ResponseInputStream<GetObjectResponse> s3Stream, String originalKey, Context context) {
        try(CSVReader reader = new CSVReader(new InputStreamReader(s3Stream))) {
            String [] line;
            while((line = reader.readNext()) != null) {
                boolean isHeader = line[0].equalsIgnoreCase("id");
                if(isHeader) continue;

                // CSV Format: id, name, email
                User user = new User(line[0], line[1], line[2]);
                processUser(user, originalKey, line, context);
            }
        } catch (CsvValidationException | IOException e) {
            context.getLogger().log("Error reading CSV: " + e.getMessage());
        }
    }

    private void processUser(User user, String originalFileKey, String[] rawLine, Context context) {
        if(valid(user)) {
            try {
                putToDynamo(user);
            } catch (Exception e) {
                context.getLogger().log("Failed to insert user " + user.getId() + ": " + e.getMessage());
                moveToErrorBucket(rawLine, originalFileKey, "DB insert failed: " + e.getMessage(), context);
            }
        }else {
            context.getLogger().log("Invalid user: " + rawLine);
            moveToErrorBucket(rawLine, originalFileKey, "Validation failed", context);
        }
    }

    private boolean valid(User user) {
        return user.getId() != null &&
                StringUtils.isNotEmpty(user.getName()) &&
                StringUtils.isNotEmpty(user.getEmail()) &&
                user.getEmail().contains("@");
    }

    private void putToDynamo(User user) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("id", AttributeValue.builder().s(user.getId()).build());
        item.put("name", AttributeValue.builder().s(user.getName()).build());
        item.put("email", AttributeValue.builder().s(user.getEmail()).build());

        PutItemRequest request = PutItemRequest.builder()
                .tableName(USERS_TABLE_NAME)
                .item(item)
                .build();

        dynamoDbClient.putItem(request);
    }

    // -------------------- Move Failed Record to Error S3 Bucket --------------------
    private void moveToErrorBucket(String[] line, String originalFileKey, String reason, Context context) {
        final String errorKey = originalFileKey + "/error_" + System.currentTimeMillis() + ".csv";
        final String csvLine = String.join(",", line) + "," + reason;
        try {
            s3Client.putObject(builder -> builder.bucket(ERROR_BUCKET)
                        .key(errorKey)
                        .build(),
                        RequestBody.fromString(csvLine));
            context.getLogger().log("Moved failed record to error bucket: " + errorKey);
        } catch (Exception e) {
            context.getLogger().log("Failed to move record to error bucket: " + e.getMessage());
        }
    }
}
