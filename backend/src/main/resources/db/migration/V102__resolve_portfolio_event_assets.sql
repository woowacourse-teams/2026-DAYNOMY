ALTER TABLE portfolio_news_sources ADD COLUMN eligible_for_events BOOLEAN NOT NULL DEFAULT TRUE;

CREATE TABLE portfolio_asset_aliases (
    asset_id BIGINT NOT NULL REFERENCES assets(id) ON DELETE CASCADE,
    alias TEXT NOT NULL,
    normalized_alias TEXT NOT NULL,
    source_url TEXT NOT NULL,
    evidence_quote TEXT NOT NULL,
    verified_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (asset_id, normalized_alias)
);
CREATE INDEX idx_portfolio_alias_name ON portfolio_asset_aliases(normalized_alias);

CREATE TABLE portfolio_event_asset_matches (
    event_key VARCHAR(64) PRIMARY KEY REFERENCES portfolio_news_events(event_key) ON DELETE CASCADE,
    asset_id BIGINT REFERENCES assets(id) ON DELETE CASCADE,
    match_kind VARCHAR(20) NOT NULL CHECK (match_kind IN ('NAME','ALIAS','UNMATCHED','AMBIGUOUS','MACRO')),
    checked_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CHECK ((match_kind IN ('NAME','ALIAS')) = (asset_id IS NOT NULL))
);
