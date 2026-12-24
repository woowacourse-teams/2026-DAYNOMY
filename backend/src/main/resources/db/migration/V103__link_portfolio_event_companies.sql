CREATE TABLE portfolio_news_event_companies (
    event_key VARCHAR(64) NOT NULL,
    source_key VARCHAR(64) NOT NULL,
    extraction_version VARCHAR(160) NOT NULL,
    company_name VARCHAR(200) NOT NULL,
    asset_id BIGINT REFERENCES assets(id) ON DELETE SET NULL,
    match_kind VARCHAR(20) NOT NULL DEFAULT 'UNMATCHED'
        CHECK (match_kind IN ('NAME', 'ALIAS', 'UNMATCHED', 'AMBIGUOUS')),
    checked_at TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (event_key, source_key, extraction_version, company_name),
    FOREIGN KEY (event_key, source_key, extraction_version)
        REFERENCES portfolio_news_event_evidence(event_key, source_key, extraction_version) ON DELETE CASCADE
);
CREATE INDEX idx_portfolio_event_companies_asset ON portfolio_news_event_companies(asset_id);
