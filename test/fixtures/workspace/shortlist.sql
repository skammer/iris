WITH candidates AS (
  SELECT e.city,e.title,e.venue,e.starts,e.ends,e.url,e.cancelled,e.checked_at,
         f.feedback,c.upcoming,
         EXISTS(SELECT 1 FROM sample_sent s WHERE s.url=e.url) AS changed
  FROM sample_events e LEFT JOIN sample_feedback f USING(url)
  LEFT JOIN sample_calendar c USING(city)
  WHERE coalesce(e.ends,e.starts)>=unixepoch() AND e.starts<=unixepoch('now','+90 days')
    AND NOT EXISTS(SELECT 1 FROM sample_sent s WHERE s.url=e.url AND s.signature=e.signature)
), sessions AS (
  SELECT *,row_number() OVER (PARTITION BY city,title,venue ORDER BY changed DESC,starts,url) AS performance
  FROM candidates WHERE cancelled=0 OR changed
), ranked AS (
  SELECT *,row_number() OVER (PARTITION BY city ORDER BY changed DESC,checked_at DESC,starts,url) AS position
  FROM sessions WHERE performance=1
)
SELECT city,title,venue,starts,ends,url,cancelled,checked_at,feedback,upcoming,changed
FROM ranked WHERE position<=8 ORDER BY changed DESC,position,city LIMIT 80
