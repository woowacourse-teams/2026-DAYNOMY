CREATE TABLE portfolio_news_event_extractions (
    id UUID PRIMARY KEY,
    source_key VARCHAR(64) NOT NULL,
    extraction_version VARCHAR(160) NOT NULL,
    started_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE,
    status VARCHAR(20) NOT NULL CHECK (status IN ('RUNNING', 'SUCCESS', 'EMPTY', 'FAILED')),
    failure_reason VARCHAR(40)
);
CREATE INDEX idx_portfolio_event_extractions_source ON portfolio_news_event_extractions(source_key, extraction_version);
CREATE INDEX idx_portfolio_event_extractions_started ON portfolio_news_event_extractions(started_at);
CREATE UNIQUE INDEX uq_portfolio_event_extraction_running ON portfolio_news_event_extractions((status)) WHERE status = 'RUNNING';

CREATE TABLE portfolio_news_events (
    event_key VARCHAR(64) PRIMARY KEY,
    subject VARCHAR(200) NOT NULL,
    event_type VARCHAR(30) NOT NULL,
    occurred_on DATE,
    identity_quote TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE portfolio_news_event_evidence (
    event_key VARCHAR(64) NOT NULL REFERENCES portfolio_news_events(event_key) ON DELETE CASCADE,
    source_key VARCHAR(64) NOT NULL REFERENCES portfolio_news_sources(source_key) ON DELETE CASCADE,
    extraction_version VARCHAR(160) NOT NULL,
    fact_quote TEXT NOT NULL,
    correction_quote TEXT,
    change_kind VARCHAR(30) NOT NULL CHECK (change_kind IN ('INITIAL', 'ADDITIONAL_SOURCE', 'SOURCE_REVISION', 'CORRECTION')),
    previous_source_key VARCHAR(64),
    observed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (event_key, source_key, extraction_version)
);
CREATE INDEX idx_portfolio_event_evidence_source ON portfolio_news_event_evidence(source_key);
