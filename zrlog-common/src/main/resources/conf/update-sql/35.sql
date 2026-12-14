CREATE TABLE IF NOT EXISTS `log_publication`
(
    `id`              int(11) NOT NULL AUTO_INCREMENT,
    `user_id`         int(11) NOT NULL,
    `publish_id`      varchar(36) NOT NULL,
    `log_id`          int(11) NOT NULL DEFAULT 0,
    `article_version` int(11) NOT NULL DEFAULT 0,
    `state`           varchar(16) NOT NULL,
    `started_at`      bigint NOT NULL,
    `createdAt`       datetime(3) DEFAULT NULL,
    `updatedAt`       datetime(3) DEFAULT NULL,
    `version`         bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    UNIQUE KEY `log_publication_request` (`user_id`, `publish_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE utf8mb4_unicode_ci;
