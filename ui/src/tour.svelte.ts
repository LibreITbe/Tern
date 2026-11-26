// The welcome tour: shown once per device after the first sign-in
// (`Settings::tour_seen`), and again from Settings › Help or the command palette.
export const tour = $state({ open: false });

export function startTour() {
  tour.open = true;
}
