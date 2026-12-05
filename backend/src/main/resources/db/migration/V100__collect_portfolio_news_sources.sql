CREATE TABLE portfolio_news_collection_runs (
    id UUID PRIMARY KEY,
    target_key VARCHAR(80) NOT NULL,
    started_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE,
    status VARCHAR(20) NOT NULL CHECK (status IN ('RUNNING', 'SUCCESS', 'EMPTY', 'PARTIAL', 'FAILED')),
    candidate_count INTEGER NOT NULL DEFAULT 0 CHECK (candidate_count >= 0),
    source_keys JSONB NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(source_keys) = 'array'),
    failure_reason VARCHAR(40)
);
CREATE INDEX idx_portfolio_news_runs_target ON portfolio_news_collection_runs(target_key, started_at DESC);
CREATE INDEX idx_portfolio_news_runs_started ON portfolio_news_collection_runs(started_at);
CREATE UNIQUE INDEX uq_portfolio_news_running ON portfolio_news_collection_runs((status)) WHERE status = 'RUNNING';

CREATE TABLE portfolio_news_sources (
    source_key VARCHAR(64) PRIMARY KEY,
    url TEXT NOT NULL,
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    body_truncated BOOLEAN NOT NULL,
    published_on DATE,
    first_collected_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_collected_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX idx_portfolio_news_sources_collected ON portfolio_news_sources(last_collected_at);
