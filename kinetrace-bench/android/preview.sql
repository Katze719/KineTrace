-- Start tracking a target before capturing the trace. Keep the target in view.
-- adb -e shell perfetto -b 32mb -t 15s -a dev.kinetrace.silent -o /data/misc/perfetto-traces/kt.trace view gfx
-- adb -e pull /data/misc/perfetto-traces/kt.trace
-- trace_processor_shell query -f kinetrace-bench/android/preview.sql kt.trace
-- Times are elapsed wall time. Nested stages overlap their parent.
WITH stages AS (
  SELECT name, ts, dur FROM slice
  WHERE dur > 0 AND name IN (
    'wait for image','camera poll','downsample Y','YUV to RGBA','prepare Y',
    'Y / tracking / crop','tracker','crop','mask inference','mask prompt','EdgeTAM','mask render',
    'mask refine','preview overlay','debug publish','MagicTouch','isolate tap',
    'RGBA to bitmap','effect update','echo capture','transform matte','GL preview','GL submit',
    'GL echo capture','GL acquire','GL mask upload','effect record','GL export','trail draw'
  )
), masks AS (
  SELECT t.name, c.ts, c.value FROM counter c JOIN counter_track t ON c.track_id=t.id
  WHERE t.name IN ('mask ready','accepted mask')
), delivered AS (
  -- A second inference can begin before the first result is delivered.
  -- Join by camera timestamp to exclude rejected and obsolete results.
  SELECT r.ts AS done, a.ts AS refined FROM masks r JOIN masks a ON a.value=r.value
  WHERE r.name='mask ready' AND a.name='accepted mask' AND a.ts>=r.ts
), samples AS (
  SELECT name, dur/1000.0 AS us FROM stages
  UNION ALL
  SELECT 'mask delivery wait', (refined-done)/1000.0 FROM delivered
  UNION ALL
  SELECT 'mask ready to next analysis',
    ((SELECT min(ts) FROM stages WHERE name='Y / tracking / crop' AND ts>=refined)-done)/1000.0
  FROM delivered
  UNION ALL
  SELECT replace(t.name, ' us', ''), c.value FROM counter c JOIN counter_track t ON c.track_id=t.id
    WHERE t.name IN ('input to overlay us','preview age us')
)
SELECT name,count(*) AS n, round(percentile(us,50),1) AS median_us,
       round(percentile(us,95),1) AS p95_us, round(avg(us),1) AS mean_us
FROM samples WHERE us IS NOT NULL GROUP BY name ORDER BY mean_us DESC;


-- Count each source frame once, including when a selection animation redraws it.
-- These are app updates. Display presentation requires a separate frame timeline.
WITH events AS (
  SELECT name, ts FROM slice WHERE name IN ('tracker','mask inference') AND dur>0
  UNION ALL
  SELECT t.name, min(c.ts) FROM counter c JOIN counter_track t ON c.track_id=t.id
  WHERE t.name IN ('overlay camera frame','accepted mask')
  GROUP BY t.name, c.value
), intervals AS (
  SELECT name, (ts-lag(ts) OVER (PARTITION BY name ORDER BY ts))/1e6 AS gap_ms
  FROM events
)
SELECT name, count(*) AS frames, round(1000/avg(gap_ms),2) AS fps,
       round(percentile(gap_ms,95),2) AS p95_gap_ms
FROM intervals GROUP BY name;
