CREATE TABLE IF NOT EXISTS `log_draft`
(
    `id`           int(11) NOT NULL AUTO_INCREMENT,
    `log_id`       int(11) NOT NULL,
    `user_id`      int(11) NOT NULL,
    `base_version` int(11) NOT NULL,
    `draft_json`   longtext NOT NULL,
    `createdAt`    datetime(3) DEFAULT NULL,
    `updatedAt`    datetime(3) DEFAULT NULL,
    `version`      bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`),
    UNIQUE KEY `log_draft_article_user` (`log_id`, `user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE utf8mb4_unicode_ci;
