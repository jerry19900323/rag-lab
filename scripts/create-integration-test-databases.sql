-- Run with a local MySQL administrative account. This creates only dedicated test schemas.
CREATE DATABASE IF NOT EXISTS rag_lab_integration_test
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

CREATE DATABASE IF NOT EXISTS rag_lab_integration_upgrade_test
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
