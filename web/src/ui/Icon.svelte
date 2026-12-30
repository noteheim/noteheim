<script module lang="ts">
  const paths = {
    // Centered by its weight and not by its edges: the wing on the right makes it look off in a circle.
    send: "M2.5 13 18.500 5l-5 16-3.500-6.500zM10 14.500 18.500 5",
    plus: "M12 5v14M5 12h14",
    minus: "M5 12h14",
    muted: "M4 9.500v5h3.500L12 18.500v-13L7.500 9.500zM16 9.500l5 5M21 9.500l-5 5",
    pin: "M12 21c-4-4.500-6.500-7.500-6.500-11a6.500 6.500 0 0 1 13 0c0 3.500-2.500 6.500-6.500 11M12 12.500a2.500 2.500 0 1 0 0-5 2.500 2.500 0 0 0 0 5",
    stop: "M7 7h10v10H7z",
    emoji: "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18M8.500 14.500a4.500 4.500 0 0 0 7 0M9 9.500v.01M15 9.500v.01",
    search: "M10.500 17a6.500 6.500 0 1 0 0-13 6.500 6.500 0 0 0 0 13M20 20l-4.800-4.800",
    settings: "M4 7h9M17 7h3M4 17h3M11 17h9M15 9.200a2.200 2.200 0 1 0 0-4.400 2.200 2.200 0 0 0 0 4.400M9 19.200a2.200 2.200 0 1 0 0-4.400 2.200 2.200 0 0 0 0 4.400",
    close: "M6 6l12 12M18 6 6 18",
    back: "M19 12H5M11 6l-6 6 6 6",
    next: "M9 6l6 6-6 6",
    down: "M12 5v14M6 13l6 6 6-6",
    older: "M5 15.5l7-7 7 7",
    newer: "M5 8.5l7 7 7-7",
    calendar: "M4 6h16v14H4zM4 10.5h16M8.5 3.5V8M15.5 3.5V8",
    check: "m5 12.500 4.500 4.500L19 7.500",
    square: "M7 4.500h10a2.500 2.500 0 0 1 2.500 2.500v10a2.500 2.500 0 0 1-2.500 2.500H7A2.500 2.500 0 0 1 4.500 17V7A2.500 2.500 0 0 1 7 4.500",
    checklist: "M4 6.500l1.500 1.500L8.500 5M4 16.500l1.500 1.500 3-3M12 7h8M12 17h8",
    poll: "M5 20v-7M12 20V4M19 20v-11",
    clock: "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18M12 7v5l3 2",
    bell: "M6 16.500V11a6 6 0 0 1 12 0v5.500l1.500 1.500h-15zM10 20.500h4",
    alert: "M12 8v5M12 16.500v.01M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18",
    copy: "M9 9h11v11H9zM15 9V4H4v11h5",
    edit: "M4 20l1-4L16.500 4.500l3 3L8 19z",
    trash: "M5 7h14M10 7V4h4v3M7 7l1 13h8l1-13",
    download: "M12 4v11M7 11l5 5 5-5M5 20h14",
    select: "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18M8 12.500l3 3 5-6",
    link: "M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1",
    file: "M6 3h8l4 4v14H6zM14 3v4h4",
    play: "M8 5v14l11-7z",
    pause: "M9 6v12M15 6v12",
    mic: "M12 15a3.5 3.5 0 0 0 3.5-3.5v-5a3.5 3.5 0 0 0-7 0v5A3.5 3.5 0 0 0 12 15M5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3",
    lock: "M6 11h12v9H6zM8.5 11V8a3.5 3.5 0 0 1 7 0v3",
    text: "M5 7h14M5 12h14M5 17h8",
    snippet: "M5 4h14v16H5zM8.500 8.500h7M8.500 12h7M8.500 15.500h4",
    list: "M9 6.500h11M9 12h11M9 17.500h11M4.500 6.500v.01M4.500 12v.01M4.500 17.500v.01",
    code: "M8.500 7l-5 5 5 5M15.500 7l5 5-5 5",
    table: "M4 6.500a1.500 1.500 0 0 1 1.500-1.500h13a1.500 1.500 0 0 1 1.500 1.500v11a1.500 1.500 0 0 1-1.500 1.500h-13A1.500 1.500 0 0 1 4 17.500zM4 10h16M4 14.500h16M12 10v9",
    quote: "M5 5v14M10 7h10M10 12h10M10 17h6",
    expand: "M14 4h6v6M20 4l-7 7M10 20H4v-6M4 20l7-7",
    read: "M2.500 12S6 5.500 12 5.500 21.500 12 21.500 12 18 18.500 12 18.500 2.500 12 2.500 12M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6",
    more: "M12 6v.01M12 12v.01M12 18v.01",
    home: "M3 13 13.500 4M21 13 10.500 4M6 10.500V20h12v-9.500",
    crop: "M7 2.500V17h14.500M2.500 7H17v14.500",
    rotate: "M20 12a8 8 0 1 1-2.500-5.800M20 3.500v4.500h-4.500",
    brush: "M9.500 14.500 19 4.500l1.500 1.500-9.500 10M9.500 14.500c-3 0-3.500 2-3.500 3.500S5 20.500 3.500 20.500c4 1 8 0 7.500-4z",
    letters: "M5 7V5h14v2M12 5v14M9 19h6",
    undo: "M8.500 5 4 9.500 8.500 14M4 9.500h10a5.500 5.500 0 0 1 0 11h-4",
    retry: "M19 12a7 7 0 1 1-2-5M19 4v4h-4",
  };
  export type IconName = keyof typeof paths;
</script>

<script lang="ts">
  let { name, size = 24 }: { name: IconName; size?: number } = $props();
</script>

<svg width={size} height={size} viewBox="0 0 24 24" fill={name === "play" ? "currentColor" : "none"} stroke="currentColor"
  stroke-width={name === "more" ? 3 : 1.8} stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d={paths[name]} /></svg>
