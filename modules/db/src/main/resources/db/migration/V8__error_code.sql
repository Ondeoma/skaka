-- 録画・議事録の失敗をエラーコード（ErrorCode の SKAKA-xxxx）で持つ. 画面と API はコードから決まった文言を出す.
-- 前の版も同時に動けるよう、今の error・file_error の列は残し、決まった文言を書き続ける（コードの無い行は、その文言を出す）.
alter table recording add column error_code text default null;
alter table minutes add column error_code text default null;
alter table minutes add column file_error_code text default null;
