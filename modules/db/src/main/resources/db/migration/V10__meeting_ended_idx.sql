-- 保存の期限（CHAT_RETENTION_DAYS・TRANSCRIPT_RETENTION_DAYS）を過ぎた会議を、終わった時刻で探す
create index meeting_ended_idx on meeting (ended_at) where ended_at is not null;
