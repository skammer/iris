#![no_std]
#![no_main]
extern "C" { fn sql_execute(ptr:*const u8,len:usize)->i32; }
#[no_mangle]
pub extern "C" fn run() -> i32 {
    let sql = b"INSERT INTO culture_calendar(city,upcoming,next_start)
      SELECT city,count(*) FILTER (WHERE live),min(starts) FILTER (WHERE live)
      FROM (SELECT city,starts,(cancelled=0 AND coalesce(ends,starts)>=unixepoch()) AS live FROM culture_events)
      GROUP BY city ON CONFLICT(city) DO UPDATE SET upcoming=excluded.upcoming,next_start=excluded.next_start";
    (unsafe {sql_execute(sql.as_ptr(),sql.len())} < 0) as i32
}
#[panic_handler]
fn panic(_: &core::panic::PanicInfo)->!{loop{}}
